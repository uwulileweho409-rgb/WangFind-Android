package com.wangfind.android.ops

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** All removals are confined to fresh synthetic JVM test directories. */
class TrashOwnershipTest {
    @get:Rule val temp = TemporaryFolder()

    private val volume by lazy { temp.newFolder("volume").canonicalFile }
    private val receipts by lazy { temp.newFolder("receipts").canonicalFile }
    private val ops by lazy { client() }
    private val bin get() = File(volume, TRASH)
    private fun client(progress: (OpProgress) -> Unit = {}, cancelled: () -> Boolean = { false }) =
        FileOps(listOf(volume), receipts, progress, cancelled)
    private fun slot(row: TrashEntry) = File(bin, row.id)
    private fun data(row: TrashEntry) = File(slot(row), "data")
    private fun local(row: TrashEntry) = File(receipts, row.id + ".txt")
    private fun shared(row: TrashEntry) = File(slot(row), "origin.txt")
    private fun source() = File(volume, "课题.pdf").apply { writeText("payload") }
    private fun move(from: File, to: File) = Files.move(from.toPath(), to.toPath()).toFile()

    @Test fun unchangedRecoveryPairIsCleanedAfterRestoreAndAfterConfirmedPurge() {
        val restored = ops.trash(source())
        assertEquals("payload", ops.restore(restored.id).readText())
        assertFalse(slot(restored).exists())
        assertFalse(local(restored).exists())
        val removed = ops.trash(source())
        ops.purge(removed.id)
        assertFalse(slot(removed).exists())
        assertFalse(local(removed).exists())
        assertTrue(ops.listTrash().isEmpty())
    }

    @Test fun cancellingPreparedTrashRemovesOnlyTheFreshEmptySlot() {
        val input = source()
        val cancelling = client(cancelled = {
            bin.listFiles()?.singleOrNull()?.let { File(it, "origin.txt").exists() } == true
        })
        assertThrows(CancellationException::class.java) { cancelling.trash(input) }
        assertEquals("payload", input.readText())
        assertTrue(bin.listFiles()!!.isEmpty())
        assertTrue(receipts.listFiles()!!.isEmpty())
    }

    @Test fun interruptedTrashDoesNotRemoveAnUnrelatedOriginFile() {
        val input = source()
        val saved = File(temp.root, "saved")
        val cancelling = client(cancelled = {
            val dir = bin.listFiles()?.singleOrNull()
            val meta = dir?.let { File(it, "origin.txt") }
            if (meta?.isFile == true) {
                move(meta, saved)
                meta.writeText("foreign")
                true
            } else false
        })
        assertThrows(CancellationException::class.java) { cancelling.trash(input) }
        assertEquals("payload", input.readText())
        val dir = bin.listFiles()!!.single()
        assertEquals("foreign", File(dir, "origin.txt").readText())
        assertEquals(saved.readText(), receipts.listFiles()!!.single().readText())
        assertTrue(ops.listTrash().isEmpty())
    }

    @Test fun restoreKeepsSwappedFileEvenWhenItsBytesAreIdentical() {
        val row = ops.trash(source())
        val saved = File(temp.root, "saved")
        var checks = 0
        val restoring = client(cancelled = {
            if (++checks == 2) {
                move(shared(row), saved)
                shared(row).writeBytes(saved.readBytes())
            }
            false
        })
        assertEquals("payload", restoring.restore(row.id).readText())
        assertEquals(saved.readText(), shared(row).readText())
        assertTrue(local(row).isFile)
        assertFalse(data(row).exists())
        assertTrue(ops.listTrash().isEmpty())
    }

    @Test fun confirmedPurgeRefusesAnUnownedPairAndRestorePreservesTheForeignEntry() {
        val row = ops.trash(source())
        val saved = move(shared(row), File(temp.root, "saved"))
        shared(row).writeBytes(saved.readBytes())
        assertThrows(IOException::class.java) { ops.purge(row.id) }
        assertEquals("payload", data(row).readText())
        assertEquals("payload", ops.restore(row.id).readText())
        assertEquals(saved.readText(), shared(row).readText())
    }

    @Test fun sameInodeAndRestoredTimeCannotAuthorizeMetadataCleanup() {
        val row = ops.trash(source())
        val meta = shared(row)
        val stamp = Files.getLastModifiedTime(meta.toPath())
        val altered = meta.readBytes().apply { this[0] = 'X'.code.toByte() }
        meta.writeBytes(altered)
        Files.setLastModifiedTime(meta.toPath(), stamp)
        assertThrows(IOException::class.java) { ops.purge(row.id) }
        assertEquals("payload", ops.restore(row.id).readText())
        assertArrayEquals(altered, meta.readBytes())
        assertTrue(local(row).isFile)
    }

    @Test fun progressAfterPayloadRemovalCannotCauseDeletionOfReplacedPrivateMetadata() {
        val row = ops.trash(source())
        val original = File(temp.root, "saved")
        val purging = client(progress = {
            if (it.files == 1L) {
                move(local(row), original)
                local(row).writeText("foreign")
            }
        })
        purging.purge(row.id)
        assertFalse(data(row).exists())
        assertEquals("foreign", local(row).readText())
        assertEquals(original.readText(), shared(row).readText())
    }

    @Test fun anUnknownChildInTheSlotSurvivesRestore() {
        val row = ops.trash(source())
        val other = File(slot(row), "other").apply { writeText("untouched") }
        assertEquals("payload", ops.restore(row.id).readText())
        assertEquals("untouched", other.readText())
        assertTrue(local(row).isFile)
        assertTrue(ops.listTrash().isEmpty())
    }

    // Model the namespace change of a remount while preserving the entire bin, including
    // its inode numbers. A test cannot reproduce physical removable-media disconnects.
    private fun replaceRootKeepingBin() {
        val detached = move(volume, File(temp.root, "old-volume"))
        Files.createDirectory(volume.toPath())
        move(File(detached, TRASH), bin)
    }

    @Test fun sameMountPathAndSamePayloadRemainRecoverableButNoLongerPurgeable() {
        val row = ops.trash(source())
        val before = data(row).toPath().stat()
        replaceRootKeepingBin()
        assertTrue(before.matches(data(row).toPath().stat()))
        val reopened = client()
        assertTrue(reopened.listTrash().single().metadataMissing)
        assertThrows(IOException::class.java) { reopened.purge(row.id) }
        assertEquals("payload", data(row).readText())
        assertEquals("payload", reopened.restore(row.id, "recovered.pdf").readText())
        assertTrue(shared(row).isFile)
        assertTrue(local(row).isFile)
    }

    @Test fun recheckTheRootEvenAfterInventoryBeforeDeletingAnIndividualNode() {
        val row = ops.trash(source())
        var checks = 0
        val purging = client(cancelled = {
            if (++checks == 3) replaceRootKeepingBin()
            false
        })
        assertThrows(IOException::class.java) { purging.purge(row.id) }
        assertTrue(File(temp.root, "old-volume").exists())
        assertEquals("payload", data(row).readText())
    }

    @Test fun aReplacedSlotCannotBeRestoredUnderTheOriginalSelection() {
        val row = ops.trash(source())
        var checks = 0
        val restoring = client(cancelled = {
            if (++checks == 2) {
                val detached = move(slot(row), File(temp.root, "old-slot"))
                Files.createDirectory(slot(row).toPath())
                move(File(detached, "data"), data(row))
                move(File(detached, "origin.txt"), shared(row))
            }
            false
        })
        assertThrows(IOException::class.java) { restoring.restore(row.id) }
        assertFalse(row.original.exists())
        assertEquals("payload", data(row).readText())
        assertTrue(shared(row).isFile)
    }

    @Test fun aReplacementRestoreFolderCannotReceiveThePayload() {
        val row = ops.trash(source())
        val target = Files.createDirectory(volume.toPath().resolve("chosen")).toFile()
        var checks = 0
        val restoring = client(cancelled = {
            if (++checks == 2) {
                move(target, File(temp.root, "detached-target"))
                Files.createDirectory(target.toPath())
                File(target, "sentinel").writeText("foreign")
            }
            false
        })
        assertThrows(IOException::class.java) { restoring.restore(row.id, destination = target) }
        assertEquals("foreign", File(target, "sentinel").readText())
        assertFalse(File(target, row.original.name).exists())
        assertEquals("payload", data(row).readText())
        assertEquals("payload", ops.restore(row.id).readText())
    }

    @Test fun versionThreeRecordsRemainRecoverableWithoutGrantingRemovalAuthority() {
        val row = ops.trash(source())
        val fields = shared(row).readLines()
        assertEquals("WangFind/5", fields[0])
        val legacy = (listOf("WangFind/3") + fields.subList(1, 8)).joinToString("\n")
        shared(row).writeText(legacy)
        local(row).writeText(legacy)
        assertTrue(ops.listTrash().single().metadataMissing)
        assertThrows(IOException::class.java) { ops.purge(row.id) }
        assertEquals("payload", ops.restore(row.id).readText())
        assertEquals(legacy, shared(row).readText())
        assertEquals(legacy, local(row).readText())
    }

    @Test fun versionFourRecordsWithValidKeysStillLackProofOfContent() {
        val row = ops.trash(source())
        val fields = shared(row).readLines()
        assertEquals("WangFind/5", fields[0])
        assertEquals(10, fields.size)
        val legacy = (listOf("WangFind/4") + fields.drop(1)).joinToString("\n")
        shared(row).writeText(legacy)
        local(row).writeText(legacy)
        assertTrue(ops.listTrash().single().metadataMissing)
        assertThrows(IOException::class.java) { ops.purge(row.id) }
        assertEquals("payload", ops.restore(row.id).readText())
        assertEquals(legacy, shared(row).readText())
        assertEquals(legacy, local(row).readText())
    }
}
