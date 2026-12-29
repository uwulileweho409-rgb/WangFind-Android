package com.wangfind.android.ops

import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A grant query can block while a download starts below an unchanged directory root. */
class Dev14DirectoryCommitTest {
    @get:Rule val temp = TemporaryFolder()
    private val root by lazy { temp.newFolder("volume").canonicalFile }
    private val other by lazy { temp.newFolder("other").canonicalFile }
    private val receipts by lazy { temp.newFolder("private").canonicalFile }
    private val roots get() = listOf(root, other)
    private val ops by lazy { FileOps(roots, receipts) }
    private val source by lazy {
        File(root, "selected").also {
            assertTrue(File(it, "nested").mkdirs())
            File(it, "nested/note.txt").writeText("original")
        }
    }

    private fun addDownload(folder: File) {
        val before = folder.toPath().stat()
        val nested = File(folder, "nested").toPath()
        val stamp = nested.stat().lastModifiedTime()
        File(folder, "nested/download.part").writeText("new arrival")
        // Even a filesystem with coarse timestamps must see the simulated change.
        Files.setLastModifiedTime(nested, FileTime.fromMillis(stamp.toMillis() + 10_000))
        assertNotEquals(stamp, nested.stat().lastModifiedTime())
        assertTrue(before.matches(folder.toPath().stat()))
    }

    private fun checkFolder(folder: File, download: Boolean) {
        assertEquals("original", File(folder, "nested/note.txt").readText())
        val partial = File(folder, "nested/download.part")
        if (download) assertEquals("new arrival", partial.readText()) else assertFalse(partial.exists())
    }

    private fun bindFolder(client: FileOps = ops): FileOps {
        val selected = client.sourceMetadata(source)
        return client.onSourceTreeCheck { path, current ->
            assertEquals(source.path, path)
            if (current != selected) throw IOException("selection changed")
        }
    }

    @Test fun sameVolumeMoveDoesNotTakeANestedDownloadStartedDuringAuthorization() {
        val out = File(root, "out").apply { assertTrue(mkdir()) }
        val client = bindFolder().onCommitCheck { addDownload(source) }
        assertThrows(IOException::class.java) { client.move(source, out) }
        checkFolder(source, download = true)
        assertFalse(File(out, source.name).exists())
    }

    private fun arrivalAfterMoveInventory(rename: Boolean) {
        val out = File(root, "out").apply { assertTrue(mkdir()) }
        var queries = 0
        val client = bindFolder().onCommitCheck { if (++queries == 2) addDownload(source) }
        assertThrows(IOException::class.java) {
            if (rename) client.rename(source, "renamed") else client.move(source, out)
        }
        assertEquals(2, queries)
        checkFolder(source, download = true)
        assertFalse(File(root, "renamed").exists())
        assertTrue(out.listFiles()!!.isEmpty())
    }

    @Test fun sameRootMoveDetectsArrivalDuringFinalAuthorization() = arrivalAfterMoveInventory(rename = false)

    @Test fun renameDetectsArrivalDuringFinalAuthorization() = arrivalAfterMoveInventory(rename = true)

    private fun swapNestedDirectory(link: Boolean) {
        val nested = File(source, "nested").toPath()
        val held = File(root, "held").toPath()
        val parent = source.toPath().stat()
        val before = nested.stat()
        var calls = 0
        val client = bindFolder().onCommitCheck {
            if (++calls == 2) {
                Files.move(nested, held)
                if (link) Files.createSymbolicLink(nested, held) else {
                    Files.createDirectory(nested)
                    nested.resolve("note.txt").toFile().writeText("replaced")
                    Files.setLastModifiedTime(nested, before.lastModifiedTime())
                    assertEquals(before.size(), nested.stat().size())
                    assertEquals(before.lastModifiedTime(), nested.stat().lastModifiedTime())
                    assertNotEquals(before.fileKey(), nested.stat().fileKey())
                }
                Files.setLastModifiedTime(source.toPath(), parent.lastModifiedTime())
                assertTrue(parent.matches(source.toPath().stat()))
            }
        }
        assertThrows(IOException::class.java) { client.rename(source, "new") }
        assertTrue(source.isDirectory)
        assertFalse(File(root, "new").exists())
        assertEquals("original", held.resolve("note.txt").toFile().readText())
        if (link) assertTrue(Files.isSymbolicLink(nested))
        else assertEquals("replaced", nested.resolve("note.txt").toFile().readText())
    }

    @Test fun nestedReplacementWithTheSameMetadataCannotFollowTheSelection() = swapNestedDirectory(false)

    @Test fun aLinkToTheSameNestedDirectoryIsNotFollowed() = swapNestedDirectory(true)

    @Test fun aLargeDirectoryListCanRejectALateArrivalAndThenMoveNormally() {
        val label = "d".repeat(180)
        repeat(360) { assertTrue(File(source, label + it).mkdir()) }
        var queries = 0
        val client = bindFolder().onCommitCheck { if (++queries == 2) addDownload(source) }
        assertThrows(IOException::class.java) { client.rename(source, "new") }
        checkFolder(source, download = true)
        assertTrue(receipts.listFiles()!!.isEmpty())
        assertTrue(File(source, "nested/download.part").renameTo(File(root, "saved")))
        client.onCommitCheck {}
        val moved = bindFolder().rename(source, "new")
        checkFolder(moved, download = false)
        assertEquals(361, moved.listFiles()!!.size)
        assertEquals("new arrival", File(root, "saved").readText())
        assertTrue(receipts.listFiles()!!.isEmpty())
    }

    @Test fun overflowReplaysOnlyPrivateSubdirectoryRecordsAndHonoursCancellation() {
        val storage = SafeFiles(roots, receipts)
        val job = OpTask({}, { false })
        assertTrue(File(source, "nested/deeper").mkdir())
        for (mode in listOf("unchanged", "changed", "stop")) {
            DirectoryChecks(storage, bufferLimit = 24).use { check ->
                check.metadata(source.toPath(), job)
                when (mode) {
                    "unchanged" -> check.verify(job)
                    "changed" -> {
                        addDownload(source)
                        assertThrows(IOException::class.java) { check.verify(job) }
                    }
                    else -> {
                        var polls = 0
                        val stop = OpTask({}, { ++polls >= 3 })
                        assertThrows(CancellationException::class.java) { check.verify(stop) }
                    }
                }
            }
            assertTrue(receipts.listFiles()!!.isEmpty())
        }
        checkFolder(source, download = true)
    }

    @Test fun unavailablePrivateScratchCannotHarmTheSourceOrBlockAnInMemoryComparison() {
        val occupied = temp.newFile("unavailable").apply { writeText("keep") }
        val storage = SafeFiles(roots, occupied)
        val job = OpTask({}, { false })
        DirectoryChecks(storage, bufferLimit = 1).use { check ->
            assertThrows(IOException::class.java) { check.metadata(source.toPath(), job) }
        }
        checkFolder(source, download = false)
        val moved = bindFolder(FileOps(roots, occupied)).rename(source, "new")
        checkFolder(moved, download = false)
        assertEquals("keep", occupied.readText())
    }

    @Test fun renameDoesNotTakeAReplacedChildWithUnchangedSizeAndTime() {
        val original = File(source, "nested/note.txt")
        val held = File(root, "held")
        val client = bindFolder().onCommitCheck {
            val before = original.toPath().stat()
            Files.move(original.toPath(), held.toPath())
            original.writeText("replaced")
            Files.setLastModifiedTime(original.toPath(), before.lastModifiedTime())
            assertNotEquals(before.fileKey(), original.toPath().stat().fileKey())
        }
        assertThrows(IOException::class.java) { client.rename(source, "new") }
        assertEquals("original", held.readText())
        assertEquals("replaced", original.readText())
        assertFalse(File(root, "new").exists())
    }

    @Test fun lateChildOnSecondRenameRollsBackTheFirstChange() {
        val first = File(root, "first").apply { writeText("first file") }
        val firstMoved = File(root, "renamed-01")
        val client = bindFolder().onCommitCheck { if (firstMoved.exists()) addDownload(source) }
        assertThrows(IOException::class.java) {
            client.batchRename(linkedMapOf(first to firstMoved.name, source to "renamed-02"))
        }
        checkFolder(source, download = true)
        assertEquals("first file", first.readText())
        assertFalse(firstMoved.exists())
        assertFalse(File(root, "renamed-02").exists())
    }

    @Test fun trashRechecksTheDirectoryAfterThePostDigestGrantQuery() = trashArrival(2)

    @Test fun trashDetectsArrivalDuringFinalAuthorization() = trashArrival(3)

    private fun trashArrival(query: Int) {
        var calls = 0
        val client = bindFolder().onCommitCheck { if (++calls == query) addDownload(source) }
        assertThrows(IOException::class.java) { client.trash(source) }
        checkFolder(source, download = true)
        assertTrue(ops.listTrash().isEmpty())
        assertTrue(receipts.listFiles()!!.isEmpty())
        assertTrue(File(root, TRASH).listFiles()!!.isEmpty())
    }

    @Test fun restoreKeepsBothReceiptsAndThePayloadAfterAnArrivalAtThePostDigestGrantQuery() = restoreArrival(2)

    @Test fun restoreDetectsArrivalDuringFinalAuthorization() = restoreArrival(3)

    private fun restoreArrival(query: Int) {
        val saved = ops.trash(source)
        val data = File(root, "$TRASH/${saved.id}/data")
        val selected = ops.restoreMetadata(saved.id, saved.payloadBinding)
        var calls = 0
        var committed = false
        val client = ops.onCommitCheck { if (++calls == query) addDownload(data) }
        assertThrows(IOException::class.java) {
            client.restoreConfirmed(saved.id, "back", root, { assertEquals(saved, it) },
                { assertEquals(selected, it) }) { committed = true }
        }
        assertFalse(committed)
        assertFalse(File(root, "back").exists())
        checkFolder(data, download = true)
        assertEquals(saved, ops.listTrash().single())
    }

    private fun crossRootArrival(inSource: Boolean, query: Int = 2) {
        val target = File(other, source.name)
        var afterPublish = 0
        val client = bindFolder().onCommitCheck {
            if (target.exists() && ++afterPublish == query) addDownload(if (inSource) source else target)
        }
        val failure = assertThrows(PublishedMoveException::class.java) { client.move(source, other) }
        assertEquals(target, failure.destination)
        checkFolder(source, download = inSource)
        checkFolder(target, download = !inSource)
        assertTrue(ops.listTrash().isEmpty())
        assertTrue(receipts.listFiles()!!.isEmpty())
    }

    @Test fun crossRootMoveRetainsSourceOnALateSourceArrival() = crossRootArrival(inSource = true)

    @Test fun crossRootMoveRetainsSourceOnALateDestinationArrival() = crossRootArrival(inSource = false)

    @Test fun crossRootMoveDetectsSourceArrivalDuringFinalAuthorization() =
        crossRootArrival(inSource = true, query = 3)

    @Test fun crossRootMoveDetectsDestinationArrivalDuringFinalAuthorization() =
        crossRootArrival(inSource = false, query = 3)

    private fun changePublishedFile(replace: Boolean) {
        val original = File(root, "single.txt").apply { writeText("original") }
        val target = File(other, original.name)
        val held = File(other, "held")
        var afterPublish = 0
        val client = ops.onCommitCheck {
            if (target.exists() && ++afterPublish == 2) {
                val before = target.toPath().stat()
                Files.move(target.toPath(), held.toPath())
                if (replace) {
                    target.writeText("replaced")
                    Files.setLastModifiedTime(target.toPath(), before.lastModifiedTime())
                    val now = target.toPath().stat()
                    assertEquals(before.lastModifiedTime(), now.lastModifiedTime())
                    assertEquals(before.size(), now.size())
                    assertNotEquals(before.fileKey(), now.fileKey())
                }
            }
        }
        val failure = assertThrows(PublishedMoveException::class.java) { client.move(original, other) }
        assertEquals(target, failure.destination)
        assertEquals("original", original.readText())
        assertEquals("original", held.readText())
        if (replace) assertEquals("replaced", target.readText()) else assertFalse(target.exists())
        assertTrue(ops.listTrash().isEmpty())
        assertTrue(receipts.listFiles()!!.isEmpty())
    }

    @Test fun missingDestinationDuringFinalAuthorizationKeepsTheOriginal() = changePublishedFile(false)

    @Test fun sameSizeAndTimeReplacementDuringFinalAuthorizationKeepsTheOriginal() = changePublishedFile(true)

    private fun revokeDuringComparison(rename: Boolean) {
        val out = File(root, "out").apply { assertTrue(mkdir()) }
        val expected = ops.sourceMetadata(source)
        var live = true
        val client = ops.onSourceTreeCheck { _, current ->
            assertEquals(expected, current)
            // No cancellation notification, as on older devices without AppOps callbacks.
            live = false
        }.onCommitCheck { if (!live) throw SecurityException("grant revoked") }
        assertThrows(SecurityException::class.java) {
            if (rename) client.rename(source, "new") else client.move(source, out)
        }
        assertFalse(live)
        checkFolder(source, download = false)
        assertFalse(File(root, "new").exists())
        assertTrue(out.listFiles()!!.isEmpty())
    }

    @Test fun moveStillChecksTheLiveGrantAfterTheTreeWalk() = revokeDuringComparison(rename = false)

    @Test fun renameStillChecksTheLiveGrantAfterTheTreeWalk() = revokeDuringComparison(rename = true)

    private fun revokeAfterDigests(restore: Boolean) {
        val saved = if (restore) ops.trash(source) else null
        var calls = 0
        val client = ops.onCommitCheck {
            // The successful second query may be stale by the end of a long directory walk.
            if (++calls > 2) throw SecurityException("grant revoked")
        }
        assertThrows(SecurityException::class.java) {
            if (saved == null) client.trash(source) else client.restore(saved.id)
        }
        if (saved == null) {
            checkFolder(source, download = false)
            assertTrue(ops.listTrash().isEmpty())
            assertTrue(receipts.listFiles()!!.isEmpty())
        } else {
            assertFalse(source.exists())
            checkFolder(File(root, "$TRASH/${saved.id}/data"), download = false)
            assertEquals(saved, ops.listTrash().single())
        }
    }

    @Test fun trashStillChecksTheLiveGrantAfterTheTreeWalk() = revokeAfterDigests(restore = false)

    @Test fun restoreStillChecksTheLiveGrantAfterTheTreeWalk() = revokeAfterDigests(restore = true)

    @Test fun aMissingReceiptDuringTheDirectoryCheckLeavesTheSourceInPlace() {
        var called = false
        val kept = File(temp.root, "receipt-copy")
        val client = FileOps(roots, receipts, cancelled = {
            if (!called && Thread.currentThread().stackTrace.any {
                    it.className == DirectoryChecks::class.java.name && it.methodName == "verify"
                }) {
                called = true
                val record = receipts.listFiles()!!.single { it.name.endsWith(".txt") }
                Files.move(record.toPath(), kept.toPath())
            }
            false
        })
        assertThrows(IOException::class.java) { client.trash(source) }
        assertTrue(called)
        checkFolder(source, download = false)
        assertTrue(kept.length() > 0L)
    }

    @Test fun cancellationDuringFinalDirectoryComparisonStillStopsPublication() {
        var cancelled = false
        val client = FileOps(roots, receipts, cancelled = { cancelled })
        val expected = client.sourceMetadata(source)
        client.onSourceTreeCheck { _, current ->
            assertEquals(expected, current)
            cancelled = true
        }
        assertThrows(CancellationException::class.java) { client.rename(source, "new") }
        checkFolder(source, download = false)
        assertFalse(File(root, "new").exists())
    }

    @Test fun aLateNameConflictDoesNotOverwriteAndTheUnchangedFolderCanBeRetried() {
        val target = File(root, "occupied")
        val client = bindFolder().onCommitCheck { target.writeText("keep") }
        assertThrows(FileAlreadyExistsException::class.java) { client.rename(source, target.name) }
        checkFolder(source, download = false)
        assertEquals("keep", target.readText())
        client.onCommitCheck {}
        checkFolder(client.rename(source, "free"), download = false)
        assertEquals("keep", target.readText())
    }
}
