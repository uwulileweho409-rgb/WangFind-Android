package com.wangfind.android.jobs

import com.wangfind.android.WangFind
import com.wangfind.android.model.Op
import com.wangfind.android.ops.FileOps
import com.wangfind.android.ops.TRASH
import com.wangfind.android.ops.VerificationProgress
import com.wangfind.android.ops.matches
import com.wangfind.android.ops.stat
import com.wangfind.android.storage.Browser
import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = WangFind::class)
class Dev14RestoreBoundaryTest : QueueGrantFixture() {
    private val receipts get() = File(app.filesDir, "recovery")
    private val ops get() = FileOps(listOf(primary, card), receipts)

    @Test fun regularFileAtAnotherVolumesBinPathDoesNotBlockRestore() = otherVolume(Op.RESTORE)
    @Test fun regularFileAtAnotherVolumesBinPathDoesNotBlockPurge() = otherVolume(Op.PURGE)

    @Test fun symlinkAtAnotherVolumesBinPathCannotBeTreatedAsARegularFile() = refuseUnsafeSlot {
        val target = temp.newFile("outside").apply { writeText("untouched") }
        Files.createSymbolicLink(File(card, TRASH).toPath(), target.toPath())
        target
    }

    @Test fun aRegularFileAtTheSameSlotIdIsNotARegularFileAtTheBinPath() = refuseUnsafeSlot { id ->
        val bin = File(card, TRASH).apply { assertTrue(mkdir()) }
        File(bin, id).apply { writeText("untouched") }
    }

    private fun refuseUnsafeSlot(prepare: (String) -> File) {
        val client = ops
        val file = original("memo.txt")
        val row = client.trash(file)
        val unrelated = prepare(row.id)
        assertThrows(IOException::class.java) { client.restore(row.id) }
        assertThrows(IOException::class.java) { client.purge(row.id) }
        assertFalse(file.exists())
        assertEquals("untouched", unrelated.readText())
        assertEquals("source-memo.txt", File(primary, "$TRASH/${row.id}/data").readText())
        assertEquals(row, client.listTrash().single())
    }

    private fun otherVolume(op: Op) = runBlocking {
        val client = ops
        val file = original("memo.txt")
        val row = client.trash(file)
        val unrelated = File(card, TRASH).apply { writeText("unrelated file") }
        assertEquals(row, client.listTrash().single())
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.results.first() }
        }
        assertTrue(queue.submit(Command.Files(op, listOf(Browser.trash(row)))))
        val done = result.await()
        assertEquals("unrelated file", unrelated.readText())
        assertFalse(done.message, done.failed)
        if (op == Op.RESTORE) assertEquals("source-memo.txt", file.readText()) else assertFalse(file.exists())
        assertTrue(client.listTrash().isEmpty())
        assertFalse(File(primary, "$TRASH/${row.id}").exists())
        assertFalse(File(receipts, "${row.id}.txt").exists())
    }

    private fun directory(name: String): File = File(primary, name).apply {
        assertTrue(File(this, "inner").mkdirs())
        File(this, "inner/note.txt").writeText("before")
    }

    @Test fun collisionReadsNoContentAndSuccessfulRecoveryKeepsTheOriginalTwoPasses() {
        for (source in listOf(original("note.txt"), directory("project"))) {
            val row = ops.trash(source)
            source.writeText("keep")
            val meter = VerificationProgress {}
            val client = FileOps(listOf(primary, card), receipts, progress = meter)
            val trees = mutableListOf<String>()
            fun restore(name: String) = client.restoreConfirmed(row.id, name, primary, {}, { trees.add(it) }) {}
            assertThrows(FileAlreadyExistsException::class.java) { restore(source.name) }
            assertEquals(0L, meter.bytesRead)
            assertEquals(if (row.directory) 1 else 0, trees.size)
            val restored = restore("recovered-" + source.name)
            assertTrue(restored.exists())
            assertEquals(row.size * 2, meter.bytesRead)
            if (row.directory) {
                assertEquals(2, trees.size)
                assertEquals(trees.first(), trees.last())
            } else assertTrue(trees.isEmpty())
            assertEquals("keep", source.readText())
        }
    }

    @Test fun verifiedFolderCannotRestoreAReplacementNestedDuringThePrompt() =
        directoryConflict(legacy = false, replace = true)

    @Test fun restoreOnlyFolderCannotRestoreAReplacementNestedDuringThePrompt() =
        directoryConflict(legacy = true, replace = true)

    @Test fun changeBeforeSelectionStillAllowsRecoveryUnderANewName() =
        directoryConflict(legacy = false, replace = false)

    private fun directoryConflict(legacy: Boolean, replace: Boolean) = runBlocking {
        val client = ops
        val writer = if (legacy) FileOps(listOf(primary, card), temp.newFolder("old-private")) else client
        val folder = directory("project")
        val row = writer.trash(folder)
        val slot = File(primary, "$TRASH/${row.id}")
        val data = File(slot, "data")
        val child = File(data, "inner/note.txt")
        val shared = File(slot, "origin.txt")
        val local = File(receipts, "${row.id}.txt")
        val proof = shared.readBytes()
        // Restore must still accept a tree edited before selection, regardless of its old purge stamp.
        if (!replace) child.writeText("changed before selection")
        val selected = Browser.trash(client.listTrash().single())
        assertEquals(if (legacy) "lost" else row.id, selected.identity)
        folder.writeText("keep")
        assertTrue(queue.submit(Command.Files(Op.RESTORE, listOf(selected))))
        val prompt = prompt(folder.name)
        assertTrue(prompt.canRename)
        val held = File(temp.root, "held")
        if (replace) {
            val rootBefore = data.toPath().stat()
            val before = child.toPath().stat()
            Files.move(child.toPath(), held.toPath())
            child.writeText("edited")
            Files.setLastModifiedTime(child.toPath(), before.lastModifiedTime())
            val after = child.toPath().stat()
            assertNotEquals(before.fileKey(), after.fileKey())
            assertEquals(before.size(), after.size())
            assertEquals(before.lastModifiedTime(), after.lastModifiedTime())
            assertTrue(rootBefore.matches(data.toPath().stat()))
        }
        val alternate = File(primary, "restored")
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.results.first() }
        }
        assertTrue(queue.resolve(prompt, alternate.name))
        val done = result.await()
        assertEquals("keep", folder.readText())
        assertNull(queue.retry.value)
        if (replace) {
            assertTrue("A nested replacement was restored under the approved name", done.failed)
            assertNull(done.location)
            assertFalse(alternate.exists())
            assertEquals("before", held.readText())
            assertEquals("edited", child.readText())
            assertArrayEquals(proof, shared.readBytes())
            if (legacy) assertFalse(local.exists()) else assertArrayEquals(proof, local.readBytes())
            assertEquals(row.id, client.listTrash().single().id)
        } else {
            assertFalse(done.message, done.failed)
            assertEquals(alternate, done.location)
            assertEquals("changed before selection", File(alternate, "inner/note.txt").readText())
            assertTrue(client.listTrash().isEmpty())
        }
    }

    @Test fun firstRestoreConflictCannotRebindAReplacedChildOfTheNextFolder() = runBlocking {
        val client = ops
        val first = client.trash(directory("alpha"))
        val second = client.trash(directory("beta"))
        val occupied = File(primary, "alpha").apply { writeText("keep") }
        val data = File(primary, "$TRASH/${second.id}/data")
        val child = File(data, "inner/note.txt")
        val held = File(temp.root, "held")
        val rootBefore = data.toPath().stat()
        val before = child.toPath().stat()
        assertTrue(queue.submit(Command.Files(Op.RESTORE, listOf(first, second).map(Browser::trash))))
        val shown = prompt("alpha")
        assertTrue(shown.canSkip)
        Files.move(child.toPath(), held.toPath())
        child.writeText("edited")
        Files.setLastModifiedTime(child.toPath(), before.lastModifiedTime())
        val after = child.toPath().stat()
        assertNotEquals(before.fileKey(), after.fileKey())
        assertEquals(before.size(), after.size())
        assertEquals(before.lastModifiedTime(), after.lastModifiedTime())
        assertTrue(rootBefore.matches(data.toPath().stat()))
        val outcome = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.results.first() }
        }
        assertTrue(queue.resolve(shown, ""))
        val done = outcome.await()
        assertEquals("keep", occupied.readText())
        assertEquals("before", held.readText())
        assertFalse("a later folder was restored with a replacement child", File(primary, "beta").exists())
        assertEquals("edited", child.readText())
        assertTrue(done.failed)
        assertNull(done.location)
        assertNull(queue.retry.value)
        assertEquals(setOf(first, second), client.listTrash().toSet())
    }

    @Test fun retryAfterTemporaryReceiptLossCannotRebindAReplacedNestedChild() = runBlocking {
        val client = ops
        val selected = client.trash(directory("project"))
        val occupied = File(primary, "project").apply { writeText("keep") }
        val slot = File(primary, "$TRASH/${selected.id}")
        val data = File(slot, "data")
        val child = File(data, "inner/note.txt")
        val rootBefore = data.toPath().stat()
        val before = child.toPath().stat()
        assertTrue(queue.submit(Command.Files(Op.RESTORE, listOf(Browser.trash(selected)))))
        val shown = prompt("project")
        val offline = Files.move(slot.toPath(), File(primary, "offline-slot").toPath())
        val failure = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.results.first() }
        }
        assertTrue(queue.resolve(shown, "recovered"))
        assertTrue(failure.await().failed)
        assertFalse(File(primary, "recovered").exists())
        val retry = requireNotNull(queue.retry.value)
        // Return the same slot and payload root. Only its nested file has a different identity.
        Files.move(offline, slot.toPath())
        val held = Files.move(child.toPath(), File(temp.root, "held").toPath()).toFile()
        child.writeText("edited")
        Files.setLastModifiedTime(child.toPath(), before.lastModifiedTime())
        val after = child.toPath().stat()
        assertNotEquals(before.fileKey(), after.fileKey())
        assertEquals(before.size(), after.size())
        assertEquals(before.lastModifiedTime(), after.lastModifiedTime())
        assertTrue(rootBefore.matches(data.toPath().stat()))
        assertEquals(selected, client.listTrash().single())
        val keeper = Files.move(occupied.toPath(), File(primary, "keeper").toPath()).toFile()
        val outcome = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.results.first() }
        }
        queue.retryLast(retry.id)
        val done = outcome.await()
        assertEquals("keep", keeper.readText())
        assertEquals("before", held.readText())
        assertFalse("retry adopted a replacement child under the original name", occupied.exists())
        assertFalse("retry adopted a replacement child under the alternative name", File(primary, "recovered").exists())
        assertEquals("edited", child.readText())
        assertTrue(done.failed)
        assertNull(done.location)
        assertNull(queue.retry.value)
        assertEquals(selected, client.listTrash().single())
    }

    @Test fun retryAfterTemporaryReceiptLossCanRestoreTheSameDirectoryTree() = runBlocking {
        val client = ops
        val selected = client.trash(directory("project"))
        val occupied = File(primary, "project").apply { writeText("keep") }
        val slot = File(primary, "$TRASH/${selected.id}")
        assertTrue(queue.submit(Command.Files(Op.RESTORE, listOf(Browser.trash(selected)))))
        val shown = prompt("project")
        val offline = Files.move(slot.toPath(), File(primary, "offline-slot").toPath())
        val failure = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.results.first() }
        }
        assertTrue(queue.resolve(shown, "recovered"))
        assertTrue(failure.await().failed)
        val retry = requireNotNull(queue.retry.value)
        Files.move(offline, slot.toPath())
        assertEquals(selected, client.listTrash().single())
        val keeper = Files.move(occupied.toPath(), File(primary, "keeper").toPath()).toFile()
        val outcome = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.results.first() }
        }
        queue.retryLast(retry.id)
        val done = outcome.await()
        assertFalse(done.message, done.failed)
        assertEquals("keep", keeper.readText())
        assertEquals("retry must retain the user's resolved name", File(primary, "recovered"), done.location)
        assertFalse(occupied.exists())
        assertEquals("before", File(requireNotNull(done.location), "inner/note.txt").readText())
        assertTrue(client.listTrash().isEmpty())
        assertFalse(slot.exists())
        assertFalse(File(receipts, "${selected.id}.txt").exists())
        assertNull(queue.retry.value)
    }

    @Test fun resumedNameBelongsOnlyToItsOriginalReceipt() = resumedBatchName(skip = false)

    @Test fun resumedNameCollisionOffersSkipWithoutRetargetingTheNextReceipt() = resumedBatchName(skip = true)

    private fun resumedBatchName(skip: Boolean) = runBlocking {
        val client = ops
        val head = client.trash(original("alpha.txt"))
        val tail = client.trash(original("beta.txt"))
        val occupied = File(primary, "alpha.txt").apply { writeText("keep") }
        val slot = File(primary, "$TRASH/${head.id}")
        val recovered = File(primary, "saved.txt")
        val rows = listOf(head, tail).map(Browser::trash)
        assertTrue(queue.submit(Command.Files(Op.RESTORE, rows)))
        val shown = prompt("alpha.txt")
        val offline = Files.move(slot.toPath(), File(primary, "offline-slot").toPath())
        val failure = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.results.first() }
        }
        assertTrue(queue.resolve(shown, recovered.name))
        assertTrue(failure.await().failed)
        val retry = requireNotNull(queue.retry.value)
        Files.move(offline, slot.toPath())
        val retained = Files.move(occupied.toPath(), File(primary, "keeper.txt").toPath()).toFile()
        if (skip) recovered.writeText("third-party")
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.results.first() }
        }
        queue.retryLast(retry.id)
        if (skip) assertTrue(queue.resolve(prompt(recovered.name), ""))
        val done = result.await()
        assertFalse(done.message, done.failed)
        assertFalse("retry used the abandoned name", occupied.exists())
        assertEquals("keep", retained.readText())
        assertEquals(if (skip) "third-party" else "source-alpha.txt", recovered.readText())
        assertEquals("source-beta.txt", File(primary, "beta.txt").readText())
        assertEquals(if (skip) listOf(head) else emptyList(), client.listTrash())
        assertNull(queue.retry.value)
    }

    @Test fun aDirectoryUnavailableBeforeItsFirstInventoryCannotOfferAnUnboundRetry() = runBlocking {
        val client = ops
        val selected = client.trash(directory("project"))
        val slot = File(primary, "$TRASH/${selected.id}")
        val offline = Files.move(slot.toPath(), File(primary, "offline-slot").toPath())
        val outcome = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.results.first() }
        }
        assertTrue(queue.submit(Command.Files(Op.RESTORE, listOf(Browser.trash(selected)))))
        val done = outcome.await()
        assertTrue(done.failed)
        assertNull(done.location)
        assertNull(queue.collision.value)
        Files.move(offline, slot.toPath())
        assertEquals(selected, client.listTrash().single())
        assertEquals("before", File(slot, "data/inner/note.txt").readText())
        assertFalse(File(primary, "project").exists())
        assertNull("no child identity was ever captured for this restore", queue.retry.value)
    }

    @Test fun skippingAFolderAfterTwoConflictsDoesNotBindTheNextFolderToItsTree() = runBlocking {
        val client = ops
        val first = client.trash(directory("alpha"))
        val second = client.trash(directory("beta"))
        val occupied = listOf("alpha", "other", "beta").map { File(primary, it).apply { writeText("keep") } }
        val rows = listOf(first, second).map(Browser::trash)
        assertTrue(queue.submit(Command.Files(Op.RESTORE, rows)))
        assertTrue(queue.resolve(prompt("alpha"), "other"))
        assertTrue(queue.resolve(prompt("other"), ""))
        val shown = prompt("beta")
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.results.first() }
        }
        assertTrue(queue.resolve(shown, "recovered-beta"))
        val done = result.await()
        assertFalse(done.message, done.failed)
        assertEquals("before", File(primary, "recovered-beta/inner/note.txt").readText())
        occupied.forEach { assertEquals("keep", it.readText()) }
        assertEquals(first, client.listTrash().single())
    }
}
