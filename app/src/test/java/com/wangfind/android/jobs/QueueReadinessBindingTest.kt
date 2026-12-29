package com.wangfind.android.jobs

import android.app.AppOpsManager
import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.provider.MediaStore
import com.wangfind.android.WangFind
import com.wangfind.android.model.Op
import com.wangfind.android.ops.FileOps
import com.wangfind.android.ops.TRASH
import com.wangfind.android.ops.WORK
import com.wangfind.android.ops.matches
import com.wangfind.android.ops.stat
import com.wangfind.android.storage.Volumes
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A real resolver query can outlive the original selection, even without a conflict dialog. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = WangFind::class)
class QueueReadinessBindingTest : QueueGrantFixture() {
    class Media : ContentProvider() {
        var duringQuery: (Array<out String>?) -> Unit = {}
        var onRead: (Array<out String>?, CancellationSignal?) -> Unit = { _, _ -> }
        override fun onCreate() = true
        override fun getType(uri: Uri) = "application/octet-stream"
        override fun query(
            uri: Uri, projection: Array<out String>?, queryArgs: Bundle?, cancellationSignal: CancellationSignal?
        ): Cursor? {
            onRead(queryArgs?.getStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS), cancellationSignal)
            return super.query(uri, projection, queryArgs, cancellationSignal)
        }
        override fun query(
            uri: Uri, projection: Array<out String>?, selection: String?,
            selectionArgs: Array<out String>?, sortOrder: String?
        ): MatrixCursor {
            duringQuery(selectionArgs)
            return MatrixCursor(requireNotNull(projection))
        }
        override fun insert(uri: Uri, values: ContentValues?): Uri = error("read only")
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
            error("read only")
        override fun update(
            uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?
        ): Int = error("read only")
    }

    private fun blockedTrash(directory: Boolean, revoke: Boolean = false) = runBlocking {
        val selected = if (directory) File(primary, "folder").apply { check(mkdir()) } else original("report")
        val source = if (directory) File(selected, "report").apply { writeText("source-report") } else selected
        val info = ProviderInfo().apply { authority = MediaStore.AUTHORITY }
        val media = Robolectric.buildContentProvider(Media::class.java).create(info).get()
        val entered = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val release = CountDownLatch(1)
        media.onRead = { paths, signal ->
            if (paths?.contains(source.path) == true) {
                val active = requireNotNull(signal)
                active.setOnCancelListener {
                    cancelled.countDown()
                    release.countDown()
                }
                entered.countDown()
                release.await(15, TimeUnit.SECONDS)
                active.throwIfCanceled()
            }
        }
        try {
            assertTrue(queue.submit(Command.Files(Op.TRASH, listOf(entry(selected)))))
            assertTrue("MediaStore query did not start", entered.await(10, TimeUnit.SECONDS))
            val id = queue.rows.value.single().id
            if (revoke) authorize(AppOpsManager.MODE_IGNORED) else queue.cancel(id)
            // A cancelled job must interrupt the provider before the provider itself returns.
            assertTrue("MediaStore query still blocks the queue", cancelled.await(2, TimeUnit.SECONDS))
            withTimeout(10_000) { queue.rows.first { it.singleOrNull()?.running == false } }
            assertEquals("已停止", queue.rows.value.single().status)
            assertEquals("source-report", source.readText())
            assertEquals(setOf(selected), primary.listFiles()!!.toSet())
            if (revoke) {
                assertFalse(Volumes.granted(app))
                authorize(AppOpsManager.MODE_ALLOWED)
            }
            barrier()
            assertEquals("source-report", source.readText())
        } finally {
            release.countDown()
        }
    }

    @Test fun cancellingTrashInterruptsTheFileReadinessQuery() = blockedTrash(directory = false)

    @Test fun cancellingTrashInterruptsTheSelectedTreesReadinessQuery() = blockedTrash(directory = true)

    @Test fun grantRevocationInterruptsReadinessBeforeTrash() = blockedTrash(directory = false, revoke = true)

    private enum class ChildChange { PARTIAL, REPLACE, NONE }

    private fun changedNestedChild(op: Op, change: ChildChange, sameRoot: Boolean = false) = runBlocking {
        val folder = File(primary, "selected")
        val inner = File(folder, "inner").apply { check(mkdirs()) }
        val source = File(inner, "report.txt").apply { writeText("before") }
        val partial = File(inner, "unfinished.pdf.part")
        val held = File(temp.root, "held")
        val archive = File(primary, "bundle.zip")
        val sibling = if (op == Op.BATCH_RENAME) original("companion") else null
        val destination = when {
            sameRoot -> File(primary, "out").apply { check(mkdir()) }
            op == Op.COPY || op == Op.CUT -> card
            else -> null
        }
        val name = when (op) {
            Op.ZIP -> archive.name
            Op.RENAME, Op.BATCH_RENAME -> "renamed-"
            else -> ""
        }
        val rootBefore = folder.toPath().stat()
        val before = source.toPath().stat()
        val info = ProviderInfo().apply { authority = MediaStore.AUTHORITY }
        val media = Robolectric.buildContentProvider(Media::class.java).create(info).get()
        val fired = AtomicBoolean()
        media.duringQuery = { paths ->
            // For a batch, change the first tree during the *last* selected item's query.
            val watched = sibling ?: source
            if (paths?.contains(watched.path) == true && fired.compareAndSet(false, true)) {
                if (change == ChildChange.REPLACE) {
                    Files.move(source.toPath(), held.toPath())
                    source.writeText("edited")
                    Files.setLastModifiedTime(source.toPath(), before.lastModifiedTime())
                    val after = source.toPath().stat()
                    assertNotEquals(before.fileKey(), after.fileKey())
                    assertEquals(before.size(), after.size())
                    assertEquals(before.lastModifiedTime(), after.lastModifiedTime())
                } else if (change == ChildChange.PARTIAL) partial.writeText("partial")
                assertTrue(rootBefore.matches(folder.toPath().stat()))
            }
        }
        val outcome = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.results.first() }
        }
        val selected = listOfNotNull(folder, sibling).map(::entry)
        assertTrue(queue.submit(Command.Files(op, selected, name, destination)))
        val done = outcome.await()
        assertTrue("MediaStore did not inspect the selection", fired.get())
        assertNull(queue.retry.value)
        assertNull(queue.collision.value)
        for (root in listOf(primary, card)) {
            assertFalse("staging left behind", root.walkTopDown().any { it.name.startsWith(WORK) })
        }
        if (change != ChildChange.NONE) {
            assertTrue("the changed folder was moved into trash", folder.isDirectory)
            assertFalse("the changed folder was archived", archive.exists())
            assertEquals(if (change == ChildChange.REPLACE) "edited" else "before", source.readText())
            if (change == ChildChange.REPLACE) assertEquals("before", held.readText())
            else assertEquals("partial", partial.readText())
            sibling?.let { assertEquals("source-companion", it.readText()) }
            assertEquals(setOfNotNull(folder, sibling, destination?.takeIf { sameRoot }), primary.listFiles()!!.toSet())
            assertTrue(card.listFiles()!!.isEmpty())
            destination?.let { assertTrue(it.listFiles()!!.isEmpty()) }
            assertTrue(done.failed)
            assertNull(done.location)
            assertTrue(done.recover.isEmpty())
        } else {
            assertFalse(done.message, done.failed)
            val retired = op == Op.TRASH || op == Op.CUT && !sameRoot
            val receipts = FileOps(listOf(primary, card), File(app.filesDir, "recovery")).listTrash()
            if (retired) {
                val record = receipts.single()
                assertEquals(folder, record.original)
                assertTrue(record.receiptPairIntact)
                assertEquals("before", File(primary, "$TRASH/${record.id}/data/inner/report.txt").readText())
                if (op == Op.TRASH) assertEquals(record.id, done.recover.single().path)
            } else assertTrue(receipts.isEmpty())
            if (op == Op.COPY || op == Op.ZIP) assertEquals("before", source.readText())
            else assertFalse(folder.exists())
            when (op) {
                Op.COPY, Op.CUT -> {
                    val result = File(requireNotNull(destination), folder.name)
                    assertEquals(result, done.location)
                    assertEquals("before", File(result, "inner/report.txt").readText())
                }
                Op.RENAME -> assertEquals("before", File(primary, "renamed-/inner/report.txt").readText())
                Op.BATCH_RENAME -> {
                    assertEquals("before", File(primary, "renamed-01/inner/report.txt").readText())
                    assertEquals("source-companion", File(primary, "renamed-02").readText())
                    assertFalse(requireNotNull(sibling).exists())
                }
                Op.ZIP -> java.util.zip.ZipFile(archive).use { zip ->
                    val member = requireNotNull(zip.getEntry("selected/inner/report.txt"))
                    assertEquals("before", zip.getInputStream(member).bufferedReader().use { it.readText() })
                }
                Op.TRASH -> assertNull(done.location)
                else -> error("unexpected operation")
            }
        }
    }

    @Test fun lateNestedPartialCannotBeTrashedDuringReadiness() = changedNestedChild(Op.TRASH, ChildChange.PARTIAL)

    @Test fun lateNestedPartialCannotBeZippedDuringReadiness() = changedNestedChild(Op.ZIP, ChildChange.PARTIAL)

    @Test fun lateNestedReplacementCannotBeTrashedDuringReadiness() = changedNestedChild(Op.TRASH, ChildChange.REPLACE)

    @Test fun lateNestedReplacementCannotBeZippedDuringReadiness() = changedNestedChild(Op.ZIP, ChildChange.REPLACE)

    @Test fun lateNestedReplacementCannotBeCopied() = changedNestedChild(Op.COPY, ChildChange.REPLACE)

    @Test fun lateNestedReplacementCannotBeMovedOnTheSameRoot() =
        changedNestedChild(Op.CUT, ChildChange.REPLACE, sameRoot = true)

    @Test fun lateNestedReplacementCannotBeMovedAcrossRoots() = changedNestedChild(Op.CUT, ChildChange.REPLACE)

    @Test fun lateNestedReplacementCannotBeRenamed() = changedNestedChild(Op.RENAME, ChildChange.REPLACE)

    @Test fun lateNestedReplacementStopsTheBatchRename() = changedNestedChild(Op.BATCH_RENAME, ChildChange.REPLACE)

    @Test fun unchangedNestedTreeCanBeCopied() = changedNestedChild(Op.COPY, ChildChange.NONE)

    @Test fun unchangedNestedTreeCanBeMovedOnTheSameRoot() = changedNestedChild(Op.CUT, ChildChange.NONE, sameRoot = true)

    @Test fun unchangedNestedTreeCanBeMovedAcrossRoots() = changedNestedChild(Op.CUT, ChildChange.NONE)

    @Test fun unchangedNestedTreeCanBeRenamed() = changedNestedChild(Op.RENAME, ChildChange.NONE)

    @Test fun unchangedNestedTreeCanBeBatchRenamed() = changedNestedChild(Op.BATCH_RENAME, ChildChange.NONE)

    @Test fun unchangedNestedTreeCanBeTrashed() = changedNestedChild(Op.TRASH, ChildChange.NONE)

    @Test fun unchangedNestedTreeCanBeZipped() = changedNestedChild(Op.ZIP, ChildChange.NONE)

    private fun laterDirectoryDuringConflict(op: Op, replace: Boolean) = runBlocking {
        val first = original("occupied.txt")
        val existing = File(card, first.name).apply { writeText("keep") }
        val folder = File(primary, "next")
        val nested = File(folder, "inner").apply { check(mkdirs()) }
        val child = File(nested, "report.txt").apply { writeText("before") }
        val held = File(temp.root, "held")
        val target = File(card, folder.name)
        val before = child.toPath().stat()
        val rootBefore = folder.toPath().stat()
        val command = Command.Files(op, listOf(entry(first), entry(folder)), destination = card)
        assertTrue(queue.submit(command))
        val shown = prompt(first.name)
        assertTrue(shown.canSkip)
        if (replace) {
            Files.move(child.toPath(), held.toPath())
            child.writeText("edited")
            Files.setLastModifiedTime(child.toPath(), before.lastModifiedTime())
            val after = child.toPath().stat()
            assertNotEquals(before.fileKey(), after.fileKey())
            assertEquals(before.size(), after.size())
            assertEquals(before.lastModifiedTime(), after.lastModifiedTime())
            assertTrue(rootBefore.matches(folder.toPath().stat()))
        }
        val outcome = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.results.first() }
        }
        assertTrue(queue.resolve(shown, ""))
        val done = outcome.await()
        assertEquals("source-occupied.txt", first.readText())
        assertEquals("keep", existing.readText())
        assertNull(queue.retry.value)
        assertNull(queue.collision.value)
        assertFalse(card.walkTopDown().any { it.name.startsWith(WORK) })
        assertFalse(primary.walkTopDown().any { it.name.startsWith(WORK) })
        val receipts = FileOps(listOf(primary, card), File(app.filesDir, "recovery")).listTrash()
        if (replace) {
            assertFalse("skip allowed a changed later directory to publish", target.exists())
            assertEquals("before", held.readText())
            assertEquals("edited", child.readText())
            assertEquals(setOf(first, folder), primary.listFiles()!!.toSet())
            assertEquals(setOf(existing), card.listFiles()!!.toSet())
            assertTrue(receipts.isEmpty())
            assertTrue(done.failed)
            assertNull(done.location)
        } else {
            assertFalse(done.message, done.failed)
            assertEquals(target, done.location)
            assertEquals("before", File(target, "inner/report.txt").readText())
            if (op == Op.CUT) {
                assertFalse(folder.exists())
                val backup = receipts.single()
                assertEquals(folder, backup.original)
                assertTrue(backup.receiptPairIntact)
                assertEquals("before", File(primary, "$TRASH/${backup.id}/data/inner/report.txt").readText())
            } else {
                assertEquals("before", child.readText())
                assertTrue(receipts.isEmpty())
            }
        }
    }

    @Test fun laterDirectoryReplacementDuringCopyConflictIsRejected() =
        laterDirectoryDuringConflict(Op.COPY, replace = true)

    @Test fun laterDirectoryReplacementDuringMoveConflictIsRejected() =
        laterDirectoryDuringConflict(Op.CUT, replace = true)

    @Test fun laterDirectoryUnchangedDuringCopyConflictCanBeCopied() =
        laterDirectoryDuringConflict(Op.COPY, replace = false)

    @Test fun laterDirectoryUnchangedDuringMoveConflictCanBeMoved() =
        laterDirectoryDuringConflict(Op.CUT, replace = false)

    private fun interceptLastQuery(request: Command.Files, duringLastQuery: () -> Unit): AtomicBoolean {
        val info = ProviderInfo().apply { authority = MediaStore.AUTHORITY }
        val media = Robolectric.buildContentProvider(Media::class.java).create(info).get()
        val fired = AtomicBoolean()
        media.duringQuery = { paths ->
            if (paths?.contains(request.entries.last().path) == true && fired.compareAndSet(false, true)) {
                duringLastQuery()
            }
        }
        return fired
    }

    private suspend fun submit(
        request: Command.Files, duringLastQuery: () -> Unit
    ): OpResult = coroutineScope {
        val fired = interceptLastQuery(request, duringLastQuery)
        val completion = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.results.first() }
        }
        assertTrue(queue.submit(request))
        completion.await().also { assertTrue("MediaStore must be queried", fired.get()) }
    }

    private suspend fun replacement(op: Op) {
        val first = original("report")
        val selected = if (op == Op.TRASH) listOf(first) else listOf(first, original("second"))
        val request = Command.Files(op, selected.map { entry(it).copy(identity = "") }, "bundle")
        val saved = File(primary, "original")
        val stamp = first.toPath().stat()
        val substitute = "x".repeat(first.length().toInt())
        val result = submit(request) {
            Files.move(first.toPath(), saved.toPath())
            first.writeText(substitute)
            Files.setLastModifiedTime(first.toPath(), stamp.lastModifiedTime())
        }
        assertEquals("source-report", saved.readText())
        assertTrue("The replacement must remain at its own path", first.isFile)
        assertEquals(substitute, first.readText())
        if (selected.size > 1) assertEquals("source-second", selected.last().readText())
        assertEquals((selected + saved).toSet(), primary.listFiles()!!.toSet())
        assertTrue(result.failed)
        assertNull(result.location)
        assertTrue(result.recover.isEmpty())
        assertNull(queue.retry.value)
    }

    @Test fun trashCannotRetireAReplacementAfterTheMediaCheck() = runBlocking { replacement(Op.TRASH) }

    @Test fun batchRenameMustRecheckEarlierSourcesAfterTheLastQuery() = runBlocking {
        replacement(Op.BATCH_RENAME)
    }

    @Test fun zipMustRecheckEarlierSourcesAfterTheLastQuery() = runBlocking { replacement(Op.ZIP) }

    @Test fun aRevokedGrantVetoesTrashBeforeTheMonitorCallbackArrives() = runBlocking {
        val source = original("report")
        // Robolectric dispatches the AppOps callback synchronously from setMode().
        // Model a missing callback so this case tests the queue's independent live check.
        app.storageGrants.close()
        val generation = app.storageGrants.generation.value
        val result = submit(Command.Files(Op.TRASH, listOf(entry(source)))) {
            authorize(AppOpsManager.MODE_IGNORED)
        }
        assertFalse(Volumes.granted(app))
        assertEquals(generation, app.storageGrants.generation.value)
        assertEquals(setOf(source), primary.listFiles()!!.toSet())
        assertEquals("source-report", source.readText())
        assertTrue(result.failed)
        assertTrue(result.recover.isEmpty())
        assertNull(queue.retry.value)
    }

    @Test fun aDeliveredRevocationRetiresTrashWithoutLeakingItsResultOrCommit() = runBlocking {
        val source = original("report")
        val generation = app.storageGrants.generation.value
        val request = Command.Files(Op.TRASH, listOf(entry(source)))
        val fired = interceptLastQuery(request) { authorize(AppOpsManager.MODE_IGNORED) }
        withTimeout(15_000) {
            // Subscribe before the old ticket. The first notifications must come from
            // the new copy, proving silence without relying on an arbitrary sleep.
            val result = async(start = CoroutineStart.UNDISPATCHED) { queue.results.first() }
            val commit = async(start = CoroutineStart.UNDISPATCHED) { queue.commits.first() }
            assertTrue(queue.submit(request))
            queue.rows.first { it.singleOrNull()?.running == false }
            queue.progress.first { it == null }
            assertTrue("MediaStore must be queried", fired.get())
            assertFalse(Volumes.granted(app))
            assertTrue(app.storageGrants.generation.value > generation)
            assertEquals(setOf(source), primary.listFiles()!!.toSet())
            assertEquals("source-report", source.readText())
            assertNull(queue.retry.value)
            assertNull(queue.collision.value)

            authorize(AppOpsManager.MODE_ALLOWED)
            assertTrue(Volumes.granted(app))
            val target = File(card, source.name)
            assertTrue(queue.submit(Command.Files(Op.COPY, listOf(entry(source)), destination = card)))
            val event = commit.await()
            assertEquals(Op.COPY, event.op)
            assertTrue(queue.isCurrentCommit(event))
            assertTrue(card in event.parents)
            assertNull(event.removed)
            val completed = result.await()
            assertFalse(completed.failed)
            assertTrue(completed.recover.isEmpty())
            assertEquals(target, completed.location)
            assertEquals("source-report", target.readText())
            assertEquals(setOf(source), primary.listFiles()!!.toSet())
            assertEquals("source-report", source.readText())
            assertNull(queue.retry.value)
        }
    }

    @Test fun aCopyCannotBeRedirectedToAReplacementDestinationDuringTheQuery() = runBlocking {
        val source = original("report")
        val target = File(card, "selected").apply { check(mkdir()) }
        val detached = File(card, "detached")
        val result = submit(Command.Files(Op.COPY, listOf(entry(source)), destination = target)) {
            Files.move(target.toPath(), detached.toPath())
            check(target.mkdir())
        }
        assertTrue(detached.listFiles()!!.isEmpty())
        assertTrue(target.listFiles()!!.isEmpty())
        assertEquals("source-report", source.readText())
        assertTrue(result.failed)
        assertNull(result.location)
        assertNull(queue.retry.value)
    }

    @Test fun anUnchangedSelectionCanStillBeCompressed() = runBlocking {
        val sources = listOf(original("report"), original("notes"))
        val result = submit(Command.Files(Op.ZIP, sources.map { entry(it) }, "bundle")) {}
        assertFalse(result.failed)
        val archive = File(primary, "bundle.zip")
        assertEquals(archive, result.location)
        java.util.zip.ZipFile(archive).use { zip ->
            assertEquals(sources.size, zip.size())
            for (source in sources) zip.getInputStream(zip.getEntry(source.name)).use {
                assertArrayEquals(source.readBytes(), it.readBytes())
            }
        }
    }

    @Test fun aLateTargetStillRequiresAnExplicitAlternateName() = runBlocking {
        val source = original("report")
        val existing = File(card, source.name)
        val alternate = File(card, "kept-both")
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            submit(Command.Files(Op.COPY, listOf(entry(source)), destination = card)) {
                existing.writeText("new owner")
            }
        }
        val conflict = prompt(existing.name)
        assertTrue(conflict.canRename)
        assertEquals("new owner", existing.readText())
        assertFalse(alternate.exists())
        assertTrue(queue.resolve(conflict, alternate.name))
        val completed = result.await()
        assertFalse(completed.failed)
        assertEquals(alternate, completed.location)
        assertEquals("source-report", alternate.readText())
        assertEquals("source-report", source.readText())
        assertEquals("new owner", existing.readText())
    }
}
