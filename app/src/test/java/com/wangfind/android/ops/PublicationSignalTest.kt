package com.wangfind.android.ops

import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PublicationSignalTest {
    @get:Rule val temp = TemporaryFolder()
    private val first by lazy { temp.newFolder("internal").canonicalFile }
    private val second by lazy { temp.newFolder("card").canonicalFile }
    private val privateDir by lazy { temp.newFolder("private").canonicalFile }
    private val roots get() = listOf(first, second)
    private val sent = mutableListOf<File>()

    private fun file(name: String) = File(first, name).apply { writeText("synthetic") }

    private fun FileOps.observe() = onPublished { file, expected ->
        assertTrue(file.isFile)
        assertFalse(file.toPath().any { reserved(it.toString()) })
        assertTrue(expected.isRegularFile && expected.fileKey() != null)
        assertTrue(expected.matches(file.toPath().stat()))
        sent.add(file)
    }

    @Test fun creationImportRestoreAndRenameNotifyOnlyVisibleRegularOutputs() {
        val client = FileOps(roots, privateDir).observe()
        val folder = client.create(first, "dir", true)
        val blank = client.create(first, "empty.txt", false)
        val imported = "synthetic".byteInputStream().use { client.importStream(it, folder, "input.pdf") }
        val renamed = client.rename(imported, "new.pdf")
        val ticket = client.trash(renamed)
        assertEquals(listOf(blank, imported, renamed), sent)
        val restored = client.restore(ticket.id)
        val gone = client.trash(blank)
        client.purge(gone.id)
        assertEquals(listOf(blank, imported, renamed, restored), sent)
        assertEquals("synthetic", restored.readText())
        assertFalse(blank.exists())
    }

    @Test fun committedTransfersReportTheDestinationAndNeverTheSourceOrRecoverySlot() {
        val client = FileOps(roots, privateDir).observe()
        val original = file("source")
        val folder = client.create(first, "sub", true)
        val copied = client.copy(original, folder)
        val local = client.move(copied, first, "moved")
        val moved = client.move(local, second)
        assertEquals(listOf(copied, local, moved), sent)
        assertEquals(original.readText(), moved.readText())
        assertEquals(1, client.listTrash().size)
    }

    @Test fun recursiveCopiesAndExtractionEmitOnlyClaimsFromThePublishedInventory() {
        val client = FileOps(roots, privateDir).observe()
        val dir = tempFolder("input")
        File(dir, "a.pdf").writeText("one")
        val nested = File(dir, "nested").apply { assertTrue(mkdir()) }
        File(nested, "b.pdf").writeText("two")
        val archive = client.zip(listOf(dir), first, "bundle")
        val copy = client.copy(dir, second)
        val extracted = client.unzip(archive, second, "unpacked")
        assertEquals(5, sent.size)
        assertEquals(setOf(archive, File(copy, "a.pdf"), File(copy, "nested/b.pdf"),
            File(extracted, "input/a.pdf"), File(extracted, "input/nested/b.pdf")), sent.toSet())
        assertFalse(sent.contains(dir))
    }

    @Test fun completedBatchEmitsAfterAllNamesExistAndCancellationEmitsNothing() {
        val a = file("a")
        val b = file("b")
        val firstOut = File(first, "new-a")
        val secondOut = File(first, "new-b")
        val names = linkedMapOf(a to firstOut.name, b to secondOut.name)
        var stop = false
        val interrupted = FileOps(roots, privateDir,
            progress = { stop = it.files == 1L }, cancelled = { stop }).observe()
        assertThrows(CancellationException::class.java) { interrupted.batchRename(names) }
        assertTrue(sent.isEmpty())
        assertTrue(a.isFile && b.isFile)
        FileOps(roots, privateDir).onPublished { output, _ ->
            assertTrue(firstOut.isFile && secondOut.isFile)
            sent.add(output)
        }.batchRename(names)
        assertEquals(listOf(firstOut, secondOut), sent)
    }

    @Test fun collisionAndInterruptedStagingHaveNoSuccessfulOutputs() {
        val original = file("source")
        val conflict = File(second, original.name).apply { writeText("existing") }
        var stop = false
        val client = FileOps(roots, privateDir,
            progress = { stop = it.bytes > 0 }, cancelled = { stop }).observe()
        assertThrows(FileAlreadyExistsException::class.java) { client.copy(original, second) }
        assertThrows(CancellationException::class.java) { client.copy(original, second, "retry") }
        assertTrue(sent.isEmpty())
        assertEquals("existing", conflict.readText())
        assertEquals("synthetic", original.readText())
    }

    @Test fun aPublishedButIncompleteMoveIsNotReportedAsComplete() {
        val original = file("source")
        val blocked = temp.newFile("no-receipts")
        val client = FileOps(roots, blocked).observe()
        assertThrows(PublishedMoveException::class.java) { client.move(original, second) }
        assertTrue(sent.isEmpty())
        assertTrue(original.isFile && File(second, original.name).isFile)
        val target = File(second, "again")
        val cancelled = FileOps(roots, privateDir, cancelled = { target.isFile }).observe()
        assertThrows(PublishedMoveCancellation::class.java) { cancelled.move(original, second, target.name) }
        assertTrue(sent.isEmpty())
        assertTrue(original.isFile && target.isFile)
    }

    @Test fun callbackFailureNeverReclassifiesACompletedWriteAsAConflict() {
        val client = FileOps(roots, privateDir).onPublished { _, _ -> throw IOException("provider") }
        val file = client.create(first, "committed.txt", false)
        assertTrue(file.isFile)
        assertTrue(client.copy(file, second).isFile)
    }

    @Test fun notificationLimitDoesNotTruncateActualCopyOrRequireASecondDirectoryWalk() {
        val source = tempFolder("many")
        repeat(260) { File(source, "fixture-$it.txt").writeText("x") }
        val copied = FileOps(roots, privateDir).observe().copy(source, second)
        assertEquals(128, sent.size)
        assertEquals(128, sent.distinct().size)
        assertEquals(260, requireNotNull(copied.list()).size)
        assertTrue(sent.all { it.parentFile == copied })
    }

    private fun tempFolder(name: String) = File(first, name).apply { assertTrue(mkdir()) }
}
