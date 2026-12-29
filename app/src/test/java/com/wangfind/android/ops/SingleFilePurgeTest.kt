package com.wangfind.android.ops

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Synthetic V5 payloads only. Measure digest input bytes, not wall time or page-cache hits. */
class SingleFilePurgeTest {
    @get:Rule val temp = TemporaryFolder()
    private val volume by lazy { temp.newFolder("volume").canonicalFile }
    private val receipts by lazy { temp.newFolder("private").canonicalFile }
    private val ops by lazy { FileOps(listOf(volume), receipts) }
    private val box get() = TrashBox(SafeFiles(listOf(volume), receipts))
    private val bytes = ByteArray(1024 * 1024 + 17) { it.toByte() }
    private val stamp = FileTime.fromMillis(12345)
    private fun prepare() = ops.trash(File(volume, "sample.bin").apply { writeBytes(bytes) })
    private fun payload(row: TrashEntry) = File(volume, "$TRASH/${row.id}/data")

    @Test fun directPurgeReadsOneFullFile() {
        val row = prepare()
        val task = OpTask({}, { false })
        box.purge(row.id, task) { stamp }
        assertEquals(bytes.size.toLong(), task.hashedBytes)
        assertFalse(payload(row).parentFile!!.exists())
        assertTrue(receipts.listFiles()!!.isEmpty())
    }

    @Test fun batchPreflightCannotReplaceTheLastReadEvenIfAllTimestampsAgree() {
        val row = prepare()
        val task = OpTask({}, { false })
        assertEquals(row, box.preflightPurge(row.id, task))
        assertEquals(bytes.size.toLong(), task.hashedBytes)
        val path = payload(row).toPath()
        val original = path.stat()
        val edited = bytes.copyOf().also { it[it.lastIndex] = 42 }
        Files.write(path, edited)
        Files.setLastModifiedTime(path, original.lastModifiedTime())
        assertTrue(original.matches(path.stat()))
        assertThrows(IOException::class.java) { box.purge(row.id, task) { stamp } }
        assertEquals(bytes.size * 2L, task.hashedBytes)
        assertArrayEquals(edited, ops.restore(row.id).readBytes())
    }

    @Test fun missingChangeTimeUsesTheOriginalDoubleRead() {
        val row = prepare()
        val task = OpTask({}, { false })
        box.purge(row.id, task) { null }
        assertEquals(bytes.size * 2L, task.hashedBytes)
        assertFalse(payload(row).exists())
    }

    @Test fun changingOrLosingTheTimeDuringVerificationRetainsTheFileAndReceipts() {
        for (after in listOf(FileTime.fromMillis(12346), null)) {
            val row = prepare()
            val task = OpTask({}, { false })
            assertThrows(IOException::class.java) {
                box.purge(row.id, task) { if (task.hashedBytes == 0L) stamp else after }
            }
            assertEquals(bytes.size.toLong(), task.hashedBytes)
            assertEquals(row, ops.listTrash().single())
            assertArrayEquals(bytes, ops.restore(row.id).readBytes())
        }
    }

    @Test fun revocationOrCancellationDuringLastStatBlocksRemoval() {
        for (revoke in listOf(false, true)) {
            val row = prepare()
            var stopped = false
            val task = OpTask({}, {
                if (stopped && revoke) throw SecurityException("synthetic revocation")
                stopped
            })
            val failure = runCatching {
                box.purge(row.id, task) {
                    stopped = task.hashedBytes == bytes.size.toLong()
                    stamp
                }
            }.exceptionOrNull()
            if (revoke) assertTrue(failure is SecurityException)
            else assertTrue(failure is CancellationException)
            assertEquals(row, ops.listTrash().single())
            assertArrayEquals(bytes, ops.restore(row.id).readBytes())
        }
    }

    @Test fun editAfterLastChangeTimeSampleMustBeDetectedBeforeUnlink() {
        val row = prepare()
        val data = payload(row)
        val task = OpTask({}, { false })
        val replacement = bytes.copyOf().also { it[it.lastIndex] = 42 }
        var samples = 0
        // Emulate an already-open writer editing just after the second stat returned.
        // The next change-time sample observes it, although size and mtime still match.
        val result = runCatching {
            box.purge(row.id, task) {
                when (++samples) {
                    1 -> stamp
                    2 -> {
                        val previous = data.toPath().stat()
                        data.writeBytes(replacement)
                        Files.setLastModifiedTime(data.toPath(), previous.lastModifiedTime())
                        assertTrue(previous.matches(data.toPath().stat()))
                        stamp
                    }
                    else -> FileTime.fromMillis(12346)
                }
            }
        }
        assertTrue("must not unlink a modified file", result.exceptionOrNull() is IOException)
        assertEquals(bytes.size.toLong(), task.hashedBytes)
        assertArrayEquals(replacement, ops.restore(row.id).readBytes())
    }

    @Test fun hardLinkedPayloadRetainsFullSecondRead() {
        val row = prepare()
        val alias = File(volume, "linked.bin")
        Files.createLink(alias.toPath(), payload(row).toPath())
        val task = OpTask({}, { false })
        box.purge(row.id, task)
        assertEquals(bytes.size * 2L, task.hashedBytes)
        assertArrayEquals(bytes, alias.readBytes())
        assertFalse(payload(row).exists())
    }

    @Test fun physicalPurgeCommitIsReportedEvenWhenProgressCancels() {
        for (singleRead in listOf(true, false)) {
            val row = prepare()
            var stopped = false
            var commits = 0
            val task = OpTask({ stopped = true }, { stopped })
            assertThrows(CancellationException::class.java) {
                box.purge(row.id, task, { if (singleRead) stamp else null }) {
                    commits++
                    assertFalse(payload(row).exists())
                    assertFalse(stopped)
                }
            }
            assertEquals(1, commits)
            assertFalse(payload(row).exists())
            assertTrue(ops.listTrash().isEmpty())
        }
    }

    @Test fun aPartiallyPurgedDirectoryIsNotReportedAsCommitted() {
        val folder = File(volume, "partial").apply { mkdir() }
        File(folder, "one.txt").writeText("synthetic")
        File(folder, "two.txt").writeText("synthetic")
        val row = ops.trash(folder)
        var stopped = false
        var commits = 0
        val task = OpTask({ stopped = true }, { stopped })
        assertThrows(CancellationException::class.java) {
            box.purge(row.id, task, { null }) { commits++ }
        }
        assertEquals(0, commits)
        assertTrue(payload(row).isDirectory)
        assertEquals(1, payload(row).listFiles()!!.size)
    }

    @Test fun finalCommitAuthorizationCannotDeleteAfterRevocation() {
        val row = prepare()
        val task = OpTask({}, { false }).withCommitCheck { throw SecurityException("revoked") }
        assertThrows(SecurityException::class.java) { box.purge(row.id, task) { stamp } }
        assertEquals(row, ops.listTrash().single())
        assertArrayEquals(bytes, ops.restore(row.id).readBytes())
    }

    @Test fun fallbackReadsContentAfterBlockingFinalAuthorization() {
        val row = prepare()
        val data = payload(row)
        val replacement = bytes.copyOf().also { it[it.lastIndex] = 42 }
        var changed = false
        val task = OpTask({}, { false }).withCommitCheck {
            if (!changed) {
                val previous = data.toPath().stat()
                data.writeBytes(replacement)
                Files.setLastModifiedTime(data.toPath(), previous.lastModifiedTime())
                assertTrue(previous.matches(data.toPath().stat()))
                changed = true
            }
        }
        assertThrows(IOException::class.java) { box.purge(row.id, task) { null } }
        assertTrue(changed)
        assertEquals(bytes.size * 2L, task.hashedBytes)
        assertArrayEquals(replacement, ops.restore(row.id).readBytes())
    }

    @Test fun lateReceiptReadCannotHideRewriteOnPreciseUnixProvider() {
        val row = prepare()
        val data = payload(row).toPath()
        // This check applies only to a host/provider actually supplying an
        // independent high-resolution change timestamp. Weak providers still use
        // double content hashes and receipt checks, not an assumed reliable clock.
        org.junit.Assume.assumeNotNull(preciseUnixChangeTime(data, singleLink = false))
        val task = OpTask({}, { false })
        val replacement = bytes.copyOf().also { it[it.lastIndex] = 42 }
        var callbacks = 0
        OwnedTree(SafeFiles(listOf(volume), receipts), data).use { selected ->
            selected.record(data, data.stat(), task.hash(data))
            assertThrows(IOException::class.java) {
                selected.erase(task) {
                    if (++callbacks == 2) {
                        val previous = data.stat()
                        data.toFile().writeBytes(replacement)
                        Files.setLastModifiedTime(data, previous.lastModifiedTime())
                        assertTrue(previous.matches(data.stat()))
                    }
                }
            }
        }
        assertEquals(2, callbacks)
        assertArrayEquals(replacement, ops.restore(row.id).readBytes())
    }

    @Test fun fallbackRechecksLiveGrantAfterBothContentReads() {
        val row = prepare()
        var calls = 0
        lateinit var task: OpTask
        task = OpTask({}, { false }).withCommitCheck {
            calls++
            if (task.hashedBytes >= bytes.size * 2L) throw SecurityException("late revocation")
        }
        assertThrows(SecurityException::class.java) { box.purge(row.id, task) { null } }
        assertEquals(2, calls)
        assertEquals(bytes.size * 2L, task.hashedBytes)
        assertEquals(row, ops.listTrash().single())
        assertArrayEquals(bytes, ops.restore(row.id).readBytes())
    }

    @Test fun directoryKeepsTheFullInventoryAndPerChildRead() {
        val directory = File(volume, "folder").apply { mkdir() }
        File(directory, "only.bin").writeBytes(bytes)
        val row = ops.trash(directory)
        val task = OpTask({}, { false })
        box.purge(row.id, task) { error("directory must not enter single-file path") }
        assertEquals(bytes.size * 2L, task.hashedBytes)
        assertTrue(ops.listTrash().isEmpty())
    }
}
