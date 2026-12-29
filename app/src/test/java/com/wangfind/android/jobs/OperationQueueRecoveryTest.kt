package com.wangfind.android.jobs

import android.app.AppOpsManager
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.os.CancellationSignal
import android.os.Environment
import android.os.Process
import android.os.storage.StorageManager
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.ListingFileIdentity
import com.wangfind.android.WangFind
import com.wangfind.android.index.IndexDatabase
import com.wangfind.android.index.PrefixDatabaseCall
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Op
import com.wangfind.android.ops.FileOps
import com.wangfind.android.storage.Boundaries
import com.wangfind.android.storage.Browser
import com.wangfind.android.storage.Volumes
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.ReflectorObject
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.ShadowEnvironment
import org.robolectric.shadows.StorageVolumeBuilder

/** Stop inside the real index writer, after every file in a batch has its new name. */
@Implements(SQLiteDatabase::class)
class BatchRelocationDatabase {
    @field:ReflectorObject private lateinit var database: PrefixDatabaseCall

    @Implementation
    protected fun rawQuery(sql: String, args: Array<String>?, signal: CancellationSignal?): Cursor {
        if (signal == null && args != null && " FROM files WHERE " in sql && " AND path IN (" in sql) {
            onLookup?.invoke(args)
        }
        return database.rawQuery(sql, args, signal)
    }

    companion object {
        @Volatile internal var onLookup: ((Array<String>) -> Unit)? = null
    }
}

/** End-to-end command queue with an actual writer, real temporary files and two synthetic volumes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = WangFind::class)
class OperationQueueRecoveryTest {
    @get:Rule val temp = TemporaryFolder()
    private val app get() = ApplicationProvider.getApplicationContext<WangFind>()
    private val queue get() = app.tasks
    private lateinit var primary: File
    private lateinit var card: File

    @Before fun prepare() {
        primary = temp.newFolder("internal").canonicalFile
        card = temp.newFolder("removable").canonicalFile
        ShadowEnvironment.addExternalDir(primary.path)
        ShadowEnvironment.addExternalDir(card.path)
        mount("1111-2222")
        authorize(AppOpsManager.MODE_ALLOWED)
        assertEquals(listOf(primary, card), Volumes.list(app).map { it.dir })
    }

    private fun authorize(mode: Int) {
        shadowOf(requireNotNull(app.getSystemService(AppOpsManager::class.java))).setMode(
            "android:manage_external_storage", app.applicationInfo.uid, app.packageName, mode
        )
    }

    private fun mount(serial: String) {
        val manager = shadowOf(requireNotNull(app.getSystemService(StorageManager::class.java)))
        manager.resetStorageVolumeList()
        val owner = Process.myUserHandle()
        manager.addStorageVolume(
            StorageVolumeBuilder("primary", primary, "Internal", owner, Environment.MEDIA_MOUNTED)
                .setIsPrimary(true).build()
        )
        manager.addStorageVolume(
            StorageVolumeBuilder(serial, card, "Removable", owner, Environment.MEDIA_MOUNTED)
                .setIsPrimary(false).setIsRemovable(true).setFsUuid(serial).build()
        )
    }

    @After fun stopWorkersBeforeRemovingSyntheticVolumes() {
        runBlocking { withTimeout(15_000) { app.processScope.coroutineContext.job.cancelAndJoin() } }
        app.index.close()
    }

    private fun original(name: String) = File(primary, name).apply { writeText("source-" + name) }

    private fun entry(file: File): Entry {
        val stat = requireNotNull(Boundaries.stat(file))
        return Entry(file.path, file.name, stat.directory, stat.bytes, stat.modified, identity = stat.identity)
    }

    private suspend fun prompt(name: String) =
        withTimeout(15_000) { queue.collision.filterNotNull().first { it.name == name } }

    private suspend fun finished() {
        withTimeout(15_000) { queue.rows.first { it.isNotEmpty() && it.none(QueueRow::running) } }
    }

    private suspend fun seedRows(files: List<File>): List<Entry> {
        val index = app.index
        index.setRoots(setOf(primary.path, card.path))
        val batch = index.begin(primary.path, full = true)
        index.upsert(batch, files.map { entry(it).copy(root = primary.path) })
        index.finishDirectory(batch, primary.path)
        index.finish(batch, success = true)
        return files.map { requireNotNull(index.get(it.path)) }
    }

    // Install before opening this test application's index. Only the derived path
    // update fails. Reads, initial inserts and filesystem operations stay real.
    private suspend fun abortRelocations(files: List<File>): List<Entry> {
        IndexDatabase(app, "wangfind.db").use { db ->
            db.writableDatabase.execSQL(
                """CREATE TRIGGER block_relocation BEFORE UPDATE OF path ON files
                   WHEN OLD.path <> NEW.path
                   BEGIN SELECT RAISE(ABORT,'synthetic-relocation'); END;"""
            )
        }
        val rows = seedRows(files)
        val index = app.index
        // Prove the injected failure reaches FileIndex.relocate on this connection.
        try {
            index.relocate(rows.first().path, File(primary, "probe").path, primary.path)
            fail("Relocation trigger was not exercised")
        } catch (failure: SQLiteException) {
            assertTrue("Unexpected SQLite failure", "synthetic-relocation" in failure.message.orEmpty())
        }
        assertEquals(rows.first(), index.get(rows.first().path))
        return rows
    }

    private fun assertCompletedWithRepair(result: OpResult) {
        assertFalse(result.message, result.failed)
        assertTrue(result.message, result.message.contains("完成"))
        assertTrue(result.message, result.message.contains("搜索索引待局部核对"))
        assertEquals(result.message, queue.rows.value.single().status)
        assertNull(queue.retry.value)
        assertNull(queue.collision.value)
    }

    @SQLiteMode(SQLiteMode.Mode.NATIVE)
    @Test fun renameKeepsPhysicalSuccessWhenIndexRelocationAborts() = runBlocking {
        val source = original("before")
        val destination = File(primary, "after")
        val rows = abortRelocations(listOf(source))
        val outcome = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.results.first() }
        }
        assertTrue(queue.submit(Command.Files(Op.RENAME, rows, name = destination.name)))
        val result = outcome.await()
        assertFalse(source.exists())
        assertEquals("source-before", destination.readText())
        assertCompletedWithRepair(result)
        assertEquals(destination, result.location)
    }

    @SQLiteMode(SQLiteMode.Mode.NATIVE)
    @Test fun cutContinuesAfterPostCommitIndexAbort() = runBlocking {
        val sources = listOf("one", "two").map(::original)
        val destination = File(primary, "target").apply { assertTrue(mkdir()) }
        val rows = abortRelocations(sources)
        val outcome = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.results.first() }
        }
        assertTrue(queue.submit(Command.Files(Op.CUT, rows, destination = destination)))
        val result = outcome.await()
        for (source in sources) {
            assertFalse("Source ${source.name} was not moved", source.exists())
            assertEquals("source-${source.name}", File(destination, source.name).readText())
        }
        assertEquals(setOf("one", "two"), destination.list()!!.toSet())
        assertCompletedWithRepair(result)
    }

    @SQLiteMode(SQLiteMode.Mode.NATIVE)
    @Test fun ignoredCutKeepsSuccessAfterIndexForgetAbort() = runBlocking {
        val source = original("move-me")
        val destination = File(primary, "ignored").apply { assertTrue(mkdir()) }
        app.options.ignored = listOf(destination.name)
        IndexDatabase(app, "wangfind.db").use { db ->
            db.writableDatabase.execSQL(
                """CREATE TRIGGER block_forget BEFORE DELETE ON files WHEN OLD.name='move-me'
                   BEGIN SELECT RAISE(ABORT,'synthetic-forget'); END;"""
            )
        }
        val rows = seedRows(listOf(source))
        try {
            app.index.forget(source.path)
            fail("Forget trigger was not exercised")
        } catch (failure: SQLiteException) {
            assertTrue("Unexpected SQLite failure", "synthetic-forget" in failure.message.orEmpty())
        }
        assertEquals(rows.single(), app.index.get(source.path))
        val outcome = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.results.first() }
        }
        assertTrue(queue.submit(Command.Files(Op.CUT, rows, destination = destination)))
        val result = outcome.await()
        val moved = File(destination, source.name)
        assertFalse(source.exists())
        assertEquals("source-move-me", moved.readText())
        assertNull(app.index.get(moved.path))
        assertCompletedWithRepair(result)
    }

    @SQLiteMode(SQLiteMode.Mode.NATIVE)
    @Test fun batchRenameKeepsSuccessAfterIndexAbort() = runBlocking {
        val sources = listOf("left", "right").map(::original)
        val rows = abortRelocations(sources)
        app.options.favorites = sources.map { it.path }
        val outcome = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.results.first() }
        }
        assertTrue(queue.submit(Command.Files(Op.BATCH_RENAME, rows, name = "series-")))
        val result = outcome.await()
        val targets = listOf(File(primary, "series-01"), File(primary, "series-02"))
        for ((source, destination) in sources.zip(targets)) {
            assertFalse(source.exists())
            assertEquals("source-${source.name}", destination.readText())
        }
        assertCompletedWithRepair(result)
        assertEquals(targets.map { it.path }, app.options.favorites)
    }

    @Config(shadows = [BatchRelocationDatabase::class, ListingFileIdentity::class])
    @SQLiteMode(SQLiteMode.Mode.NATIVE)
    @Test fun batchRenamePreservesEverySavedPathWhenCancelledAtFirstIndexLookup() = runBlocking {
        ListingFileIdentity.root = primary
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        try {
            val sources = listOf("z-first", "a-second").map(::original)
            val rows = seedRows(sources)
            val targets = listOf(File(primary, "series-01"), File(primary, "series-02"))
            app.options.favorites = sources.reversed().map { it.path }
            app.options.recent = sources.map { it.path }
            BatchRelocationDatabase.onLookup = { args ->
                if (sources.first().path in args && targets.all { it.isFile }) {
                    entered.countDown()
                    check(resume.await(15, TimeUnit.SECONDS))
                }
            }
            assertTrue(queue.submit(Command.Files(Op.BATCH_RENAME, rows, name = "series-")))
            try {
                assertTrue("first relocation must reach SQLite", entered.await(15, TimeUnit.SECONDS))
                queue.cancel(queue.rows.value.single { it.running }.id)
            } finally {
                resume.countDown()
            }
            finished()
            assertEquals("已停止", queue.rows.value.single().status)
            assertNull(queue.retry.value)
            sources.zip(targets).forEach { (old, target) ->
                assertFalse(old.exists())
                assertEquals("source-${old.name}", target.readText())
            }
            assertEquals(targets.reversed().map { it.path }, app.options.favorites)
            assertEquals(targets.map { it.path }, app.options.recent)
        } finally {
            resume.countDown()
            BatchRelocationDatabase.onLookup = null
            ListingFileIdentity.root = null
        }
    }

    @Config(shadows = [ListingFileIdentity::class])
    @SQLiteMode(SQLiteMode.Mode.NATIVE)
    @Test fun replacedSourceCannotMoveOldIndexIdentity() = runBlocking {
        ListingFileIdentity.root = primary
        try {
            val source = original("reused")
            val old = seedRows(listOf(source)).single()
            assertTrue(old.identity.isNotBlank())
            // Hold the old inode open under a different name, preventing reuse.
            val held = Files.move(source.toPath(), File(temp.root, "held").toPath()).toFile()
            val replacement = "x".repeat(old.size.toInt())
            source.writeText(replacement)
            assertTrue(source.setLastModified(old.modified))
            val fresh = entry(source).copy(root = primary.path)
            assertEquals(old.size, fresh.size)
            assertEquals(old.modified, fresh.modified)
            assertTrue(fresh.identity.isNotBlank())
            assertNotEquals(old.identity, fresh.identity)
            assertEquals(old, app.index.get(source.path))
            val moved = File(primary, "renamed")
            val outcome = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(15_000) { queue.results.first() }
            }
            assertTrue(queue.submit(Command.Files(Op.RENAME, listOf(fresh), name = moved.name)))
            val result = outcome.await()
            assertFalse(result.message, result.failed)
            assertFalse(source.exists())
            assertEquals(replacement, moved.readText())
            assertEquals("source-reused", held.readText())
            assertEquals(fresh.identity, entry(moved).identity)
            // Reconciliation may already have indexed the new file. It must
            // never publish the old object's identity at the target path.
            val indexed = app.index.get(moved.path)
            if (indexed != null) assertEquals(fresh.identity, indexed.identity)
            assertNull(queue.retry.value)
        } finally {
            ListingFileIdentity.root = null
        }
    }

    @Test fun restoreRejectsMismatchedVerifiedReceiptAtSameSlot() = runBlocking {
        val source = original("receipt")
        val ops = FileOps(listOf(primary, card), File(app.filesDir, "recovery"))
        val current = ops.trash(source)
        assertTrue(current.receiptPairIntact)
        assertFalse(current.metadataMissing)
        val row = Browser.trash(ops.listTrash().single())
        assertEquals(current.id, row.identity)
        // Same slot, same parent, same name, different recorded trash time.
        val stale = row.copy(seen = row.seen - 1L)
        val outcome = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.results.first() }
        }
        assertTrue(queue.submit(Command.Files(Op.RESTORE, listOf(stale))))
        val result = outcome.await()
        assertTrue("A mismatched receipt must not be restored", result.failed)
        assertNull(queue.retry.value)
        assertFalse(source.exists())
        assertEquals(row, Browser.trash(ops.listTrash().single()))
        assertEquals("source-receipt", ops.restore(current.id).readText())
    }

    @Test fun multiItemRenameSkipAndCancelKeepCompletedOutputsOnly() = runBlocking {
        val files = listOf("a", "b", "c").map(::original)
        files.forEach { File(card, it.name).writeText("existing-" + it.name) }
        assertTrue(queue.submit(Command.Files(Op.COPY, files.map(::entry), destination = card)))
        assertTrue(prompt("a").canRename)
        queue.resolve(queue.collision.value, "first-copy")
        assertTrue(prompt("b").canSkip)
        queue.resolve(queue.collision.value, "")
        assertTrue(prompt("c").canSkip)
        queue.cancel(queue.rows.value.single { it.running }.id)
        finished()
        assertNull(queue.collision.value)
        assertNull(queue.retry.value)
        assertEquals("source-a", File(card, "first-copy").readText())
        assertEquals(setOf("a", "b", "c", "first-copy"), card.list()!!.toSet())
        files.forEach {
            assertEquals("source-" + it.name, it.readText())
            assertEquals("existing-" + it.name, File(card, it.name).readText())
        }
        assertTrue(queue.submit(Command.Create(card, "after-cancel", false)))
        finished()
        assertTrue(File(card, "after-cancel").isFile)
    }

    @Test fun retryIncludesOnlyUnfinishedSelectionAndNeverRewritesPreviousOutput() = runBlocking {
        val first = original("first")
        val missing = original("second")
        val selection = Command.Files(Op.COPY, listOf(entry(first), entry(missing)), destination = card)
        // Missing while queued is recoverable only if the selection already carried an object proof.
        val command = selection.copy(destinationScope = MutationScope.capture(selection, Volumes.list(app)))
        val saved = Files.move(missing.toPath(), File(primary, "saved").toPath())
        val failure = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.results.first() }
        }
        assertTrue(queue.submit(command))
        assertTrue(failure.await().failed)
        val retry = requireNotNull(queue.retry.value)
        assertEquals(listOf(command.entries.last()), retry.command.entries)
        val output = File(card, first.name)
        assertEquals(first.readText(), output.readText())
        output.writeText("later user edit")
        Files.move(saved, missing.toPath())
        queue.retryLast(retry.id)
        finished()
        assertEquals("later user edit", output.readText())
        assertEquals(missing.readText(), File(card, missing.name).readText())
        assertNull(queue.retry.value)
    }

    @Test fun revocationWhileChoosingAConflictCannotCommitTheAlternativeName() = runBlocking {
        val input = original("same")
        val existing = File(card, input.name).apply { writeText("old") }
        assertTrue(queue.submit(Command.Files(Op.CUT, listOf(entry(input)), destination = card)))
        prompt(input.name)
        authorize(AppOpsManager.MODE_IGNORED)
        assertFalse(Volumes.granted(app))
        queue.resolve(queue.collision.value, "other")
        finished()
        assertEquals("source-same", input.readText())
        assertEquals("old", existing.readText())
        assertFalse(File(card, "other").exists())
        assertNull(queue.retry.value)
    }

    @Test fun aQueuedDestructiveSelectionIsFrozenAtSubmission() = runBlocking {
        val requested = original("selected")
        val unrelated = original("other")
        assertTrue(queue.submit(Command.Create(primary, requested.name, false)))
        prompt(requested.name)
        val mutable = mutableListOf(entry(requested))
        assertTrue(queue.submit(Command.Files(Op.TRASH, mutable)))
        mutable[0] = entry(unrelated)
        queue.resolve(queue.collision.value, null)
        finished()
        assertTrue(unrelated.isFile)
        assertEquals("source-other", unrelated.readText())
        assertFalse(requested.exists())
        val ops = FileOps(listOf(primary, card), File(app.filesDir, "recovery"))
        val row = ops.listTrash().single()
        assertEquals(requested, row.original)
        assertEquals("source-selected", ops.restore(row.id).readText())
    }

    @Test fun sameMountPathWithANewCardCannotReceiveTheWaitingMove() = runBlocking {
        val input = original("same")
        File(card, input.name).writeText("old")
        val oldVolume = Volumes.list(app).single { it.dir == card }
        assertTrue(queue.submit(Command.Files(Op.CUT, listOf(entry(input)), destination = card)))
        prompt(input.name)
        val detached = Files.move(card.toPath(), File(temp.root, "detached").toPath()).toFile()
        Files.createDirectory(card.toPath())
        mount("3333-4444")
        val newVolume = Volumes.list(app).single { it.dir == card }
        assertEquals(oldVolume.root, newVolume.root)
        assertNotEquals(oldVolume.mediaName, newVolume.mediaName)
        queue.resolve(queue.collision.value, "new-name")
        finished()
        assertEquals("old", File(detached, input.name).readText())
        assertTrue(input.isFile)
        assertEquals("source-same", input.readText())
        assertTrue(card.listFiles()!!.isEmpty())
        assertNull(queue.retry.value)
    }

    @Test fun samePathWithAReplacedDestinationDirectoryCannotReceiveAnEarlierSelection() = runBlocking {
        val input = original("same")
        val parent = Files.createDirectory(card.toPath().resolve("folder")).toFile()
        File(parent, input.name).writeText("old")
        assertTrue(queue.submit(Command.Files(Op.COPY, listOf(entry(input)), destination = parent)))
        prompt(input.name)
        val previous = Files.move(parent.toPath(), card.toPath().resolve("detached")).toFile()
        Files.createDirectory(parent.toPath())
        queue.resolve(queue.collision.value, "other")
        finished()
        assertEquals("old", File(previous, input.name).readText())
        assertEquals("source-same", input.readText())
        assertTrue(parent.listFiles()!!.isEmpty())
        assertNull(queue.retry.value)
    }

    @Test fun failureAfterCrossVolumePublishDoesNotPromptForAnotherCopyOrOfferReplay() = runBlocking {
        val input = original("input")
        val recovery = File(app.filesDir, "recovery")
        assertTrue(recovery.createNewFile())
        recovery.writeText("unavailable")
        val outcome = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.results.first() }
        }
        assertTrue(queue.submit(Command.Files(Op.CUT, listOf(entry(input)), destination = card)))
        val state = withTimeout(15_000) {
            combine(queue.collision, queue.rows) { collision, rows -> collision to rows }.first { (prompt, rows) ->
                prompt != null || rows.isNotEmpty() && rows.none { it.running }
            }
        }
        if (state.first != null) queue.resolve(queue.collision.value, null)
        val result = outcome.await()
        assertEquals("source-input", input.readText())
        assertEquals("source-input", File(card, input.name).readText())
        assertEquals("unavailable", recovery.readText())
        assertNull(state.first)
        assertTrue(result.failed)
        assertTrue(result.message.contains("原位置"))
        assertNull(queue.retry.value)
    }
}
