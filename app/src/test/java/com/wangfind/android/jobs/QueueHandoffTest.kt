package com.wangfind.android.jobs

import android.app.AppOpsManager
import android.os.Environment
import android.os.Process
import android.os.storage.StorageManager
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.WangFind
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Op
import com.wangfind.android.model.mayPurge
import com.wangfind.android.ops.FileOps
import com.wangfind.android.ops.TRASH
import com.wangfind.android.ops.matches
import com.wangfind.android.ops.stat
import com.wangfind.android.storage.Boundaries
import com.wangfind.android.storage.Browser
import com.wangfind.android.storage.Volumes
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowEnvironment
import org.robolectric.shadows.StorageVolumeBuilder

/** Exercise the actual serialized writer. Stale answers must never select the next ticket. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = WangFind::class)
class QueueHandoffTest {
    @get:Rule val temp = TemporaryFolder()
    private val app get() = ApplicationProvider.getApplicationContext<WangFind>()
    private val queue get() = app.tasks
    private val root by lazy { temp.newFolder("synthetic").canonicalFile }
    private val destination by lazy { Files.createDirectory(root.toPath().resolve("out")).toFile() }
    private val name = "same.txt"

    @Before fun prepare() {
        ShadowEnvironment.addExternalDir(root.path)
        val storage = shadowOf(requireNotNull(app.getSystemService(StorageManager::class.java)))
        storage.resetStorageVolumeList()
        storage.addStorageVolume(
            StorageVolumeBuilder("primary", root, "Synthetic", Process.myUserHandle(),
                Environment.MEDIA_MOUNTED).setIsPrimary(true).build()
        )
        authorize(AppOpsManager.MODE_ALLOWED)
        assertEquals(root, Volumes.list(app).single().dir)
        // Like the foreground storage owner, publish only the granted synthetic
        // volume. A readiness query opens SQLite but does not grant relocation.
        runBlocking { app.index.setRoots(setOf(root.path)) }
        // Open the real index and check its initial state before timing a queue handoff.
        // A first conflict schedules reconciliation, which can otherwise race SQLite startup.
        assertFalse(app.index.hasWaitingChild(root.path))
    }

    private fun authorize(mode: Int) {
        shadowOf(requireNotNull(app.getSystemService(AppOpsManager::class.java))).setMode(
            "android:manage_external_storage", app.applicationInfo.uid, app.packageName, mode
        )
        assertEquals(mode == AppOpsManager.MODE_ALLOWED, Volumes.granted(app))
    }

    @After fun stopBeforeRemovingSyntheticStorage() {
        runBlocking { withTimeout(15_000) { app.processScope.coroutineContext.job.cancelAndJoin() } }
        app.index.close()
    }

    private fun source(folder: String): File {
        val parent = Files.createDirectory(root.toPath().resolve(folder)).toFile()
        return File(parent, name).apply { writeText("selected-$folder") }
    }

    private fun entry(file: File): Entry {
        val stat = requireNotNull(Boundaries.stat(file))
        return Entry(file.path, file.name, stat.directory, stat.bytes, stat.modified, identity = stat.identity)
    }

    private suspend fun prompt(previous: Collision? = null): Collision = withTimeoutOrNull(15_000) {
        queue.collision.filterNotNull().first { it !== previous }.also { assertEquals(name, it.name) }
    } ?: error("Conflict did not arrive (initial=${previous == null}, running=${queue.rows.value.count { it.running }})")

    private suspend fun finished() {
        withTimeoutOrNull(15_000) { queue.rows.first { rows -> rows.isNotEmpty() && rows.none { it.running } } }
            ?: error("Queue did not finish (conflict=${queue.collision.value != null})")
        assertNull(queue.collision.value)
        assertNull(queue.retry.value)
    }

    private fun rejectStale(first: Collision, second: Collision) {
        assertNotSame(first, second)
        assertEquals(first.title, second.title)
        assertEquals(first.name, second.name)
        assertEquals(first.canRename, second.canRename)
        assertEquals(first.canSkip, second.canSkip)
        for (answer in listOf("stale.txt", null, "")) {
            assertFalse(queue.resolve(first, answer))
            assertSame(second, queue.collision.value)
        }
        assertFalse(queue.resolve(null, "missing.txt"))
        assertSame(second, queue.collision.value)
    }

    @Test fun identicalPromptsInOneBatchRemainDistinctForASlowCollector() = runBlocking {
        val first = source("first")
        val second = source("second")
        val existing = File(destination, name).apply { writeText("existing") }
        val files = listOf(first, second).map(::entry)
        assertTrue(app.index.blockedPaths(files.map { it.path }).isEmpty())
        assertTrue(queue.submit(Command.Files(Op.COPY, files, destination = destination)))
        val shown = prompt()
        assertTrue(shown.canSkip && shown.canRename)

        // Simulate a suspended UI missing the transient null between two equal-looking prompts.
        val resume = CompletableDeferred<Unit>()
        val observed = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) {
                queue.collision.filterNotNull().first {
                    if (it === shown) resume.await()
                    it !== shown
                }
            }
        }
        assertTrue(queue.resolve(shown, ""))
        val current = prompt(shown)
        resume.complete(Unit)
        assertSame(current, observed.await())
        rejectStale(shown, current)
        assertTrue(queue.resolve(current, "approved.txt"))
        assertFalse(queue.resolve(current, "duplicate.txt"))
        finished()
        assertEquals("selected-first", first.readText())
        assertEquals("selected-second", second.readText())
        assertEquals("existing", existing.readText())
        assertEquals("selected-second", File(destination, "approved.txt").readText())
        assertEquals(setOf(name, "approved.txt"), destination.list()!!.toSet())
    }

    @Test fun aFinishedTicketsDecisionCannotStopOrRenameAnIdenticalNextTicket() = runBlocking {
        val existing = File(destination, name).apply { writeText("existing") }
        val command = Command.Create(destination, name, false)
        assertTrue(queue.submit(command))
        val shown = prompt()
        assertTrue(queue.submit(command))
        assertTrue(queue.resolve(shown, "first.txt"))
        val current = prompt(shown)
        rejectStale(shown, current)
        assertTrue(queue.resolve(current, null))
        finished()
        assertFalse(queue.resolve(current, "replay.txt"))
        assertEquals("existing", existing.readText())
        assertTrue(File(destination, "first.txt").isFile)
        assertEquals(setOf(name, "first.txt"), destination.list()!!.toSet())
    }

    @Test fun aConflictFromBeforeRevocationCannotAuthorizeTheRegrantedMove() = runBlocking {
        val source = source("original")
        val existing = File(destination, name).apply { writeText("existing") }
        val command = Command.Files(Op.CUT, listOf(entry(source)), destination = destination)
        assertTrue(queue.submit(command))
        val shown = prompt()
        authorize(AppOpsManager.MODE_IGNORED)
        queue.invalidateAccess()
        assertFalse(queue.resolve(shown, "gone.txt"))
        finished()
        assertEquals("selected-original", source.readText())
        authorize(AppOpsManager.MODE_ALLOWED)
        assertTrue(queue.submit(command))
        val current = prompt(shown)
        rejectStale(shown, current)
        assertTrue(queue.resolve(current, "approved.txt"))
        finished()
        assertFalse(source.exists())
        assertEquals("existing", existing.readText())
        assertEquals("selected-original", File(destination, "approved.txt").readText())
        assertEquals(setOf(name, "approved.txt"), destination.list()!!.toSet())
    }

    @Test fun firstPhysicalMoveNotificationArrivesWhileSecondItemWaitsForConflict() = runBlocking {
        val sourceA = source("first-move")
        val sourceB = source("second-move")
        val b = entry(sourceB)
        // Different destination names keep the first move genuinely successful.
        val moved = File(root, "first-move.txt")
        Files.move(sourceA.toPath(), moved.toPath())
        val original = entry(moved)
        File(destination, sourceB.name).writeText("occupied")
        val batch = app.index.begin(root.path, full = false)
        app.index.upsert(batch, listOf(original, b))
        app.index.finish(batch, true)
        val indexed = requireNotNull(app.index.get(moved.path))
        val event = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.commits.first() }
        }
        try {
            assertTrue(queue.submit(Command.Files(Op.CUT, listOf(original, b), destination = destination)))
            val waiting = prompt()
            val committed = event.await()
            assertEquals(Op.CUT, committed.op)
            assertEquals(original, committed.removed)
            assertTrue(destination in committed.parents)
            assertTrue(root in committed.parents)
            assertTrue(queue.isCurrentCommit(committed))
            assertFalse(moved.exists())
            assertEquals("selected-first-move", File(destination, moved.name).readText())
            assertNull(app.index.get(moved.path))
            assertEquals(indexed.id, requireNotNull(app.index.get(File(destination, moved.name).path)).id)
            // The second item is still waiting; no batch-result refresh was needed.
            assertTrue(sourceB.exists())
            assertTrue(queue.rows.value.any { it.running })
            assertTrue(queue.resolve(waiting, null))
            finished()
            assertTrue(sourceB.exists())
            assertEquals("selected-second-move", sourceB.readText())
            assertEquals("occupied", File(destination, sourceB.name).readText())
            queue.invalidateAccess()
            assertFalse(queue.isCurrentCommit(committed))
        } finally {
            event.cancel()
        }
    }

    @Test fun trashEventIdentifiesCommittedSourceAndReceiptEvenWhenLaterEntryIsStale() = runBlocking {
        val first = source("trash-first")
        val second = source("trash-stale")
        val a = entry(first)
        val b = entry(second)
        // This selected path disappeared independently before execution.
        Files.move(second.toPath(), second.toPath().resolveSibling("replacement-name"))
        val event = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.commits.first() }
        }
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.results.first() }
        }
        assertTrue(queue.submit(Command.Files(Op.TRASH, listOf(a, b))))
        val committed = event.await()
        assertEquals(Op.TRASH, committed.op)
        assertEquals(a, committed.removed)
        assertEquals(setOf(first.parentFile), committed.parents)
        assertEquals(first.path, committed.added!!.evidence)
        assertEquals(committed.added!!.path, committed.added!!.identity)
        assertTrue(result.await().failed)
        finished()
        assertFalse(first.exists())
        assertEquals("selected-trash-stale", File(second.parentFile, "replacement-name").readText())
        val ops = FileOps(listOf(root), File(app.filesDir, "recovery"))
        assertEquals("selected-trash-first", ops.restore(committed.added!!.path).readText())
    }

    private suspend fun purge(entries: List<Entry>) = coroutineScope {
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.results.first() }
        }
        assertTrue(queue.submit(Command.Files(Op.PURGE, entries)))
        val outcome = result.await()
        finished()
        outcome
    }

    @Test fun stoppingAnActivePurgeNeverPromisesDeletedContentWillBeKept() = runBlocking {
        val ops = FileOps(listOf(root), File(app.filesDir, "recovery"))
        val receipt = ops.trash(source("cancel-purge"))
        val entry = Browser.trash(ops.listTrash().single { it.id == receipt.id })
        val proof = CompletableDeferred<MutationScope>()
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.results.first() }
        }
        try {
            assertTrue(queue.submit(Command.Files(Op.PURGE, listOf(entry), selection = proof)))
            val active = withTimeout(15_000) {
                queue.rows.first { it.any { row -> row.running && row.status == "执行中" } }.single()
            }
            queue.cancel(active.id)
            val stopped = result.await()
            finished()
            assertTrue(stopped.message.contains("永久删除"))
            assertTrue(stopped.message.contains("无法恢复"))
            assertFalse(stopped.message.contains("将保留"))
            assertEquals(stopped.message, queue.rows.value.single().status)
            assertNull(queue.retry.value)
            assertEquals("selected-cancel-purge", ops.restore(receipt.id).readText())
        } finally {
            proof.cancel()
        }
    }

    @Test fun aKnownRestoreOnlyEntryStopsTheWholePurgeBeforeTheFirstRemoval() =
        missingReceipt(afterListing = false)

    @Test fun aReceiptLostAfterListingStopsThePurgeBeforeTheFirstRemoval() =
        missingReceipt(afterListing = true)

    @Test fun lostReceiptAfterFirstPurgeReportsTheIrreversiblePartialCommit() = runBlocking {
        val receipts = File(app.filesDir, "recovery")
        val ops = FileOps(listOf(root), receipts)
        val first = ops.trash(source("first-commit"))
        val second = ops.trash(source("still-recoverable"))
        val bin = File(root, TRASH)
        val firstSlot = File(bin, first.id)
        val secondSlot = File(bin, second.id)
        val shared = File(secondSlot, "origin.txt")
        val before = shared.readBytes()
        val held = temp.root.toPath().resolve("held-second-receipt")
        val selection = listOf(first, second).map { Browser.trash(it) }
        assertTrue(selection.mayPurge())
        // Subscribe before submitting. Run inline at the first physical unlink, after
        // preflight has verified both records and before the next slot can be opened.
        val change = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) {
                val committed = queue.commits.first()
                assertEquals(Op.PURGE, committed.op)
                assertEquals(selection.first(), committed.removed)
                assertFalse(File(firstSlot, "data").exists())
                assertTrue(File(firstSlot, "origin.txt").isFile)
                Files.move(shared.toPath(), held)
            }
        }
        val result = purge(selection)
        change.await()
        assertTrue(result.failed)
        assertTrue(result.recover.isEmpty())
        assertFalse(firstSlot.exists())
        assertFalse(File(receipts, first.id + ".txt").exists())
        assertArrayEquals(before, Files.readAllBytes(held))
        assertArrayEquals(before, File(receipts, second.id + ".txt").readBytes())
        assertEquals("selected-still-recoverable", File(secondSlot, "data").readText())
        val remaining = ops.listTrash().single()
        assertEquals(second.id, remaining.id)
        assertFalse(remaining.receiptPairIntact)
        assertEquals("selected-still-recoverable", ops.restore(remaining.id).readText())
        assertEquals(result.message, queue.rows.value.single().status)
        assertTrue(result.message, result.message.contains("已完成 1/2 项"))
        assertTrue(result.message, result.message.contains("无法恢复"))
    }

    @Test fun missingSharedReceiptProtectsRowsInTheBrowserAndPreviouslyApprovedQueue() = runBlocking {
        val ops = FileOps(listOf(root), File(app.filesDir, "recovery"))
        val first = ops.trash(source("eligible"))
        val second = ops.trash(source("shared-lost"))
        val before = listOf(first, second).map { Browser.trash(it) }
        assertTrue(before.mayPurge())
        Files.delete(File(root, "$TRASH/${second.id}/origin.txt").toPath())
        val rows = ops.listTrash().associateBy { it.id }
        val listed = Browser.trash(rows.getValue(second.id))
        assertEquals(second.original.path, listed.evidence)
        assertEquals("lost", listed.identity)
        assertFalse(listOf(listed).mayPurge())
        assertFalse(listOf(Browser.trash(rows.getValue(first.id)), listed).mayPurge())
        assertTrue(purge(before).failed)
        assertEquals(setOf(first.id, second.id), ops.listTrash().map { it.id }.toSet())
        assertEquals("selected-eligible", ops.restore(first.id).readText())
        assertEquals("selected-shared-lost", ops.restore(second.id).readText())
    }

    private fun missingReceipt(afterListing: Boolean) = runBlocking {
        val receipts = File(app.filesDir, "recovery")
        val ops = FileOps(listOf(root), receipts)
        val first = ops.trash(source("eligible"))
        val second = ops.trash(source("restore-only"))
        val receipt = File(receipts, second.id + ".txt").toPath()
        if (!afterListing) Files.delete(receipt)
        val rows = ops.listTrash().associateBy { it.id }
        val eligible = Browser.trash(rows.getValue(first.id))
        val lost = Browser.trash(rows.getValue(second.id))
        assertEquals(first.id, eligible.identity)
        assertEquals(if (afterListing) second.id else "lost", lost.identity)
        if (afterListing) {
            Files.delete(receipt)
            assertTrue(ops.listTrash().single { it.id == second.id }.metadataMissing)
        }
        assertTrue(purge(listOf(eligible, lost)).failed)
        assertEquals(setOf(first.id, second.id), ops.listTrash().map { it.id }.toSet())
        assertEquals("selected-eligible", ops.restore(first.id).readText())
        assertEquals("selected-restore-only", ops.restore(second.id).readText())
    }

    @Test fun twoVerifiedEntriesCanStillBePermanentlyRemoved() = purgeFileAndDirectory(edit = false)

    @Test fun anEqualLengthEditInTheLastTreeProtectsTheEarlierEntry() = purgeFileAndDirectory(edit = true)

    private fun purgeFileAndDirectory(edit: Boolean) = runBlocking {
        val receipts = File(app.filesDir, "recovery")
        val ops = FileOps(listOf(root), receipts)
        val first = ops.trash(source("first"))
        val folder = Files.createDirectory(root.toPath().resolve("directory"))
        val nested = Files.createDirectory(folder.resolve("nested"))
        Files.write(nested.resolve(name), "before".toByteArray())
        val second = ops.trash(folder.toFile())
        val rows = ops.listTrash().associateBy { it.id }
        val entries = listOf(first, second).map { Browser.trash(rows.getValue(it.id)) }
        assertTrue(entries.all { it.path == it.identity })
        val bin = File(root, TRASH)
        if (edit) {
            val payload = File(bin, "${second.id}/data/nested/$name").toPath()
            val before = payload.stat()
            Files.write(payload, "edited".toByteArray())
            Files.setLastModifiedTime(payload, before.lastModifiedTime())
            assertTrue(before.matches(payload.stat()))
            assertTrue(purge(entries).failed)
            assertEquals(rows.keys, ops.listTrash().map { it.id }.toSet())
            assertEquals("selected-first", ops.restore(first.id).readText())
            assertEquals("edited", File(ops.restore(second.id), "nested/$name").readText())
        } else {
            assertFalse(purge(entries).failed)
            assertTrue(ops.listTrash().isEmpty())
            assertTrue(bin.list()!!.isEmpty())
            assertTrue(receipts.list()!!.isEmpty())
            assertFalse(first.original.exists())
            assertFalse(second.original.exists())
        }
    }
}
