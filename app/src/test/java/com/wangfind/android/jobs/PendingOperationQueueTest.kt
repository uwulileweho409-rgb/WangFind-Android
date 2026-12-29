package com.wangfind.android.jobs

import com.wangfind.android.WangFind
import com.wangfind.android.index.LifecycleEvidence
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Op
import com.wangfind.android.storage.Volumes
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Keep the same selection and bytes. The writer's current lifecycle evidence alone changes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = WangFind::class)
class PendingOperationQueueTest : QueueGrantFixture() {
    @Before fun grantIndexForTheseSyntheticVolumes() {
        runBlocking { app.index.setRoots(Volumes.list(app).map { it.root }.toSet()) }
    }

    private suspend fun observe(selected: Entry, writing: Boolean, trashed: Boolean = false) {
        require(!selected.pending)
        // If a conflict scheduled a refresh, take the scan gate before observing the new state.
        app.sync.cancel()
        app.sync.edit(linkedSetOf()) {
            val token = app.index.begin(primary.path, full = false)
            var success = false
            try {
                app.index.upsertObserved(token, listOf(selected),
                    mapOf(selected.path to LifecycleEvidence(writing, trashed)))
                success = true
            } finally {
                app.index.finish(token, success)
            }
        }
        app.sync.cancel()
        val held = requireNotNull(app.index.get(selected.path))
        assertEquals(writing || trashed, held.pending)
        assertEquals(trashed, held.hidden)
        assertEquals(selected.size, held.size)
        assertEquals(selected.modified, held.modified)
    }

    private suspend fun result(action: () -> Unit): OpResult = coroutineScope {
        val completion = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.results.first() }
        }
        action()
        completion.await().also {
            assertNull(queue.retry.value)
            assertNull(queue.collision.value)
        }
    }

    private suspend fun rejected(request: Command.Files) {
        val denied = result { assertTrue(queue.submit(request)) }
        assertTrue(denied.failed)
        assertNull(denied.location)
        assertNull(denied.size)
        assertTrue(denied.recover.isEmpty())
    }

    private suspend fun changeWhilePrompted(op: Op) {
        val source = original("report.txt")
        val selected = entry(source)
        val rename = op == Op.RENAME
        val target = if (rename) primary else card
        val previous = File(target, if (rename) "occupied.txt" else source.name).apply { writeText("older") }
        val alternative = File(target, "alternative.txt")
        val request = if (rename) Command.Files(op, listOf(selected), previous.name)
            else Command.Files(op, listOf(selected), destination = target)
        assertTrue(queue.submit(request))
        assertTrue(prompt(previous.name).canRename)
        observe(selected, writing = true)
        val denied = result { queue.resolve(queue.collision.value, alternative.name) }
        assertTrue(denied.failed)
        assertNull(denied.location)
        assertTrue(denied.recover.isEmpty())
        assertEquals("source-report.txt", source.readText())
        assertEquals("older", previous.readText())
        assertFalse(alternative.exists())
        assertFalse(File(primary, ".wangfind-trash").exists())
    }

    @Test fun aCopyConflictMustRecheckTheCurrentRecordBeforeRetrying() = runBlocking {
        changeWhilePrompted(Op.COPY)
    }

    @Test fun aMoveConflictMustNotRetireAFileNowMarkedWriting() = runBlocking {
        changeWhilePrompted(Op.CUT)
    }

    @Test fun acceptingAnAlternativeNameCannotRenameAResumedDownload() = runBlocking {
        changeWhilePrompted(Op.RENAME)
    }

    @Test fun anExternalTrashFlagBlocksLocalTrashOfAStaleSelection() = runBlocking {
        val source = original("formal-name.pdf")
        val selected = entry(source)
        observe(selected, writing = false, trashed = true)
        rejected(Command.Files(Op.TRASH, listOf(selected)))
        assertEquals("source-formal-name.pdf", source.readText())
        assertFalse(File(primary, ".wangfind-trash").exists())
    }

    @Test fun theSameSelectionCanBeMeasuredOnlyAfterExplicitRelease() = runBlocking {
        val source = original("completed.txt")
        val selected = entry(source)
        val request = Command.Files(Op.SIZE, listOf(selected))
        observe(selected, writing = true)
        rejected(request)
        observe(selected, writing = false)
        val measured = result { assertTrue(queue.submit(request)) }
        assertFalse(measured.failed)
        assertEquals(source.length(), requireNotNull(measured.size))
        assertEquals("source-completed.txt", source.readText())
    }

    @Test fun aPendingSecondEntryPreventsPublishingTheWholeZip() = runBlocking {
        val a = original("a.txt")
        val b = original("b.txt")
        val rows = listOf(entry(a), entry(b))
        observe(rows.last(), writing = true)
        rejected(Command.Files(Op.ZIP, rows, "bundle.zip"))
        assertEquals("source-a.txt", a.readText())
        assertEquals("source-b.txt", b.readText())
        assertEquals(setOf(a.name, b.name), primary.list()!!.toSet())
    }

    @Test fun aTrashedSecondEntryPreventsTheEntireBatchRename() = runBlocking {
        val a = original("a.txt")
        val b = original("b.txt")
        val rows = listOf(entry(a), entry(b))
        observe(rows.last(), writing = false, trashed = true)
        rejected(Command.Files(Op.BATCH_RENAME, rows, "batch"))
        assertEquals("source-a.txt", a.readText())
        assertEquals("source-b.txt", b.readText())
        assertEquals(setOf(a.name, b.name), primary.list()!!.toSet())
    }

    private suspend fun folderTransfer(op: Op, inside: Boolean) {
        val source = File(primary, "folder").apply { check(mkdir()) }
        val nested = File(source, "inside").apply { check(mkdir()) }
        val ready = File(nested, "report.txt").apply { writeText("ready") }
        val neighbor = File(primary, "folder-other").apply { check(mkdir()) }
        val child = File(if (inside) nested else neighbor, "busy.txt").apply { writeText("unfinished") }
        val request = Command.Files(op, listOf(entry(source)), destination = card)
        observe(entry(child), writing = true)
        val target = File(card, source.name)
        if (inside) {
            rejected(request)
            assertEquals("ready", ready.readText())
            assertFalse(target.exists())
            assertFalse(File(primary, ".wangfind-trash").exists())
        } else {
            val completed = result { assertTrue(queue.submit(request)) }
            assertFalse(completed.failed)
            assertEquals(target, completed.location)
            assertEquals("ready", File(target, "inside/report.txt").readText())
            assertFalse(File(target, "inside/busy.txt").exists())
            if (op == Op.COPY) assertEquals("ready", ready.readText()) else assertFalse(source.exists())
        }
        assertEquals("unfinished", child.readText())
        assertTrue(card.list()!!.none { it.startsWith(".wangfind-work-") })
    }

    @Test fun aPendingNestedFileBlocksMovingItsParent() = runBlocking {
        folderTransfer(Op.CUT, inside = true)
    }

    @Test fun aPendingNestedFileBlocksCopyingItsParent() = runBlocking {
        folderTransfer(Op.COPY, inside = true)
    }

    @Test fun aPendingSiblingDoesNotBlockMovingACompleteFolder() = runBlocking {
        folderTransfer(Op.CUT, inside = false)
    }

    @Test fun aPendingSiblingDoesNotBlockCopyingACompleteFolder() = runBlocking {
        folderTransfer(Op.COPY, inside = false)
    }

    @Test fun cancellingAConflictAfterOneCopyLeavesNoRetryPromptOrTemporaryOutput() = runBlocking {
        val done = original("committed.txt")
        val waiting = original("waiting.txt")
        val existing = File(card, waiting.name).apply { writeText("existing") }
        val second = entry(waiting)
        val request = Command.Files(Op.COPY, listOf(entry(done), second), destination = card)
        assertTrue(queue.submit(request))
        val previous = prompt(waiting.name)
        assertTrue(previous.canSkip)
        assertEquals("source-committed.txt", File(card, done.name).readText())
        observe(second, writing = true)
        val stopped = result { queue.resolve(queue.collision.value, null) }
        assertNull(stopped.location)
        assertTrue(stopped.recover.isEmpty())
        assertFalse(queue.resolve(previous, "late-result.txt"))
        queue.retryLast(queue.rows.value.single().id)
        barrier()
        assertEquals(setOf(done.name, existing.name), card.list()!!.toSet())
        assertEquals("existing", existing.readText())
        assertEquals("source-committed.txt", File(card, done.name).readText())
        assertEquals("source-committed.txt", done.readText())
        assertEquals("source-waiting.txt", waiting.readText())
        assertTrue(primary.list()!!.none { it.startsWith(".wangfind-") })
        assertTrue(queue.rows.value.none { it.running })
        assertNull(queue.progress.value)
    }

    @Test fun aBlockedSiblingWithTheSamePrefixDoesNotDisableAReadyFolder() = runBlocking {
        val folder = File(primary, "report").apply { check(mkdir()) }
        val ready = File(folder, "ok.txt").apply { writeText("ready") }
        val neighbor = File(primary, "report-other").apply { check(mkdir()) }
        val held = File(neighbor, "busy.txt").apply { writeText("writing") }
        observe(entry(held), writing = true)
        val selected = entry(folder)
        val measured = result { assertTrue(queue.submit(Command.Files(Op.SIZE, listOf(selected)))) }
        assertFalse(measured.failed)
        assertEquals(ready.length(), requireNotNull(measured.size))
        assertEquals("writing", held.readText())
    }

    @Test fun aValidZipWithACompleteNameIsNotExtractedWhilePending() = runBlocking {
        val file = File(primary, "project.zip")
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("report.txt"))
            zip.write("synthetic".toByteArray())
            zip.closeEntry()
        }
        val payload = file.readBytes()
        val selected = entry(file)
        observe(selected, writing = true)
        rejected(Command.Files(Op.UNZIP, listOf(selected), "unpacked"))
        assertArrayEquals(payload, file.readBytes())
        assertEquals(setOf(file.name), primary.list()!!.toSet())
    }
}
