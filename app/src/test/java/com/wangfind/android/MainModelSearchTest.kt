package com.wangfind.android

import android.app.AppOpsManager
import android.content.ContextWrapper
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import android.os.Environment
import android.os.Looper
import android.os.Process
import android.os.storage.StorageManager
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import android.system.StructTimespec
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.index.PrefixDatabaseCall
import com.wangfind.android.jobs.Command
import com.wangfind.android.model.Action
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Filter
import com.wangfind.android.model.Op
import com.wangfind.android.model.Page
import com.wangfind.android.model.Sort
import com.wangfind.android.model.UiState
import com.wangfind.android.ops.FileOps
import com.wangfind.android.ops.TRASH
import com.wangfind.android.storage.Boundaries
import com.wangfind.android.storage.Volumes
import com.wangfind.android.ui.DirectoryMark
import com.wangfind.android.ui.DirectoryMemory
import com.wangfind.android.ui.Landing
import com.wangfind.android.ui.Naming
import com.wangfind.android.ui.Panel
import com.wangfind.android.ui.directoryKey
import com.wangfind.android.ui.requiresRangeChoice
import com.wangfind.android.ui.toAction
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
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
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.ReflectorObject
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import org.robolectric.shadows.ShadowEnvironment
import org.robolectric.shadows.StorageVolumeBuilder

/** Pause a real SQLite result after the cursor has seen its snapshot, before returning it to FileIndex. */
@Implements(SQLiteDatabase::class)
class ListingDatabase {
    @field:ReflectorObject private lateinit var database: PrefixDatabaseCall

    @Implementation
    protected fun rawQuery(sql: String, args: Array<String>?, signal: CancellationSignal?): Cursor {
        val cursor = database.rawQuery(sql, args, signal)
        val watch = observe
        if (watch != null && signal != null) {
            try {
                val offset = when {
                    sql.startsWith("SELECT query FROM history ") -> -1
                    observeBrowse && args != null && " FROM files WHERE " in sql &&
                        sql.endsWith(" LIMIT ? OFFSET ?") -> args.last().toInt()
                    args != null && " AS head CROSS JOIN files " in sql && "search_key" in sql ->
                        args.last().toInt()
                    else -> return cursor
                }
                cursor.count
                watch(signal, offset)
            } catch (e: Throwable) {
                cursor.close()
                throw e
            }
        }
        return cursor
    }

    companion object {
        @Volatile internal var observe: ((CancellationSignal, Int) -> Unit)? = null
        @Volatile internal var observeBrowse = false
    }
}

/** Default ShadowLinux supplies no usable inode. Positive retention needs a
 * genuine single-link file. Expose the host's actual attributes only under
 * this test's synthetic root and keep the unknown-identity control below. */
@Implements(Os::class)
class ListingFileIdentity {
    companion object {
        @Volatile var root: File? = null
        @Volatile var childrenOf: Set<File> = emptySet()
        @Volatile var onVisibleStat: ((File) -> Unit)? = null

        @JvmStatic @Implementation
        fun lstat(path: String): StructStat {
            val file = File(path)
            val parent = file.parentFile
            val nested = parent != null && parent in childrenOf && parent.parentFile == root &&
                Files.isDirectory(parent.toPath(), NOFOLLOW_LINKS)
            if ((parent != root && !nested) || root == null || !Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) {
                return Shadow.directlyOn(Os::class.java, "lstat", ClassParameter.from(String::class.java, path))
            }
            onVisibleStat?.invoke(file)
            val attrs = Files.readAttributes(file.toPath(), "unix:dev,ino,nlink,size,lastModifiedTime", NOFOLLOW_LINKS)
            val millis = (attrs["lastModifiedTime"] as java.nio.file.attribute.FileTime).toMillis()
            val stamp = StructTimespec(millis / 1000, millis % 1000 * 1_000_000)
            fun number(field: String) = (attrs.getValue(field) as Number).toLong()
            return StructStat(number("dev"), number("ino"), OsConstants.S_IFREG, number("nlink"),
                0, 0, 0, number("size"), stamp, stamp, stamp, 4096, 1)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = WangFind::class, shadows = [ListingDatabase::class])
@LooperMode(LooperMode.Mode.PAUSED)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class MainModelSearchTest {
    @get:Rule val files = TemporaryFolder()
    private val app get() = ApplicationProvider.getApplicationContext<WangFind>()
    private val main get() = shadowOf(Looper.getMainLooper())
    private lateinit var model: MainModel
    private val ui get() = model.state.value
    private val reads = CopyOnWriteArrayList<Pair<CancellationSignal, Int>>()
    private val release = CountDownLatch(1)
    @Volatile private var observeNative = false
    private val firstSignal get() = reads.first().first

    @Before fun prepare() {
        // Robolectric extracts its native libraries and fonts on the very first SQLite
        // open. Keep that host setup outside reconcile's 20 s limit. The app's actual
        // database is still unopened and the full first scan must finish within the limit.
        android.database.sqlite.SQLiteDatabase.create(null).close()
        val volume = files.newFolder("synthetic").canonicalFile
        ListingFileIdentity.root = volume
        ShadowEnvironment.addExternalDir(volume.path)
        val storage = shadowOf(requireNotNull(app.getSystemService(StorageManager::class.java)))
        storage.resetStorageVolumeList()
        storage.addStorageVolume(
            StorageVolumeBuilder("primary", volume, "Synthetic", Process.myUserHandle(),
                Environment.MEDIA_MOUNTED).setIsPrimary(true).build()
        )
        shadowOf(requireNotNull(app.getSystemService(AppOpsManager::class.java))).setMode(
            "android:manage_external_storage", app.applicationInfo.uid, app.packageName, AppOpsManager.MODE_ALLOWED
        )
        assertEquals(volume, Volumes.list(app).single().dir)
        val names = List(80) { "harbor-$it.txt" } + "ticket.txt"
        names.forEach { name ->
            File(volume, name).apply {
                writeText("synthetic")
                assertTrue(setLastModified(System.currentTimeMillis() - 60_000))
            }
        }
        reconcile()
        model = MainModel(app, DirectoryReadObserver { _, offset ->
            // Native directory paging has no SQLite cursor to intercept. Hold
            // the real filesystem page after enumeration, keeping the same
            // cancellation assertions as the SQLite search path.
            if (observeNative) ListingDatabase.observe?.let { watch ->
                suspendCancellableCoroutine<Unit> { continuation ->
                    val signal = CancellationSignal()
                    continuation.invokeOnCancellation { signal.cancel() }
                    try {
                        watch(signal, offset)
                        if (continuation.isActive) continuation.resumeWith(Result.success(Unit))
                    } catch (t: Throwable) {
                        if (continuation.isActive) continuation.resumeWith(Result.failure(t))
                    }
                }
            }
        })
        model.configure(false, false, emptyList())
        await("initial volume") { ui.granted && ui.path == volume.path && !ui.loading }
    }

    @After fun dispose() {
        ListingFileIdentity.onVisibleStat = null
        observeNative = false
        ListingDatabase.observeBrowse = false
        ListingDatabase.observe = null
        release.countDown()
        if (::model.isInitialized) {
            val job = model.viewModelScope.coroutineContext.job
            model.viewModelScope.cancel()
            await("model stopped") { job.isCompleted }
        }
        runBlocking { withTimeout(15_000) { app.processScope.coroutineContext.job.cancelAndJoin() } }
        main.idle()
        app.index.close()
        ListingFileIdentity.root = null
    }

    private fun reconcile(flush: Boolean = true) {
        val before = app.sync.revision.value
        runBlocking { withTimeout(20_000) { app.sync.deferred() } }
        assertTrue(app.sync.revision.value > before)
        main.idle()
        if (flush) main.idleFor(110, TimeUnit.MILLISECONDS)
    }

    private fun await(message: String, ready: () -> Boolean) = runBlocking {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (true) {
            main.idleFor(110, TimeUnit.MILLISECONDS)
            if (ready()) break
            if (System.nanoTime() >= end) {
                fail("$message, reads=${reads.size}, rows=${ui.items.size}, loading=${ui.loading}, error=${ui.error != null}")
            }
            delay(10)
        }
    }

    private fun loadPage() {
        model.act(Action.Search("harbor"))
        await("first page") { ui.page == Page.SEARCH && !ui.loading && ui.items.size == 72 && ui.more }
        assertTrue(ui.hints.isNotEmpty())
    }

    private fun holdFirstRead(action: Action = Action.Search("harbor")) = holdRead { model.act(action) }

    private fun holdRead(start: () -> Unit) {
        val started = CountDownLatch(1)
        ListingDatabase.observe = { signal, offset ->
            reads.add(signal to offset)
            if (reads.size == 1) {
                started.countDown()
                check(release.await(45, TimeUnit.SECONDS))
            }
        }
        start()
        main.idle()
        assertTrue("real listing reached its read barrier", started.await(15, TimeUnit.SECONDS))
    }

    private fun switchCriteria(change: Action, changed: (UiState) -> Boolean) {
        model.act(Action.Select(setOf(ui.items.first().path)))
        assertEquals(1, ui.selected.size)
        val captured = mutableListOf<UiState>()
        val observer = model.viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            model.state.collect { if (changed(it)) captured.add(it) }
        }
        model.act(change)
        observer.cancel()
        assertTrue(ui.loading && ui.items.isEmpty() && ui.selected.isEmpty())
        assertTrue(captured.isNotEmpty())
        for (s in captured) {
            assertTrue("new criteria with rows=${s.items.size}, hints=${s.hints.size}, loading=${s.loading}, more=${s.more}",
                s.items.isEmpty() && s.hints.isEmpty() && s.loading && !s.more && s.error == null && s.selected.isEmpty())
        }
        assertEquals(1, captured.size)
    }

    @Test fun filesPageShowsUnindexedChildWhenParentTimestampWasRestored() {
        // A directory checkpoint and an otherwise valid cached page cannot prove
        // membership: a newly created child may not change the observed mtime.
        val folder = File(ui.path)
        val stamp = folder.lastModified()
        val child = File(folder, "000-new-native.txt")
        child.writeText("synthetic native listing")
        assertTrue(child.setLastModified(System.currentTimeMillis() - 60_000))
        assertTrue(folder.setLastModified(stamp))
        assertEquals(stamp, folder.lastModified())
        assertTrue(runBlocking { app.index.lookup(listOf(child.path)) }.isEmpty())
        model.act(Action.Go(Page.FILES))
        await("native directory") { ui.page == Page.FILES && !ui.loading && ui.items.size == 72 }
        assertTrue("unindexed native child absent from the displayed first page",
            ui.items.any { it.path == child.path })
    }

    @Test fun selectAllDuringRefreshCannotStealThePendingRead() {
        model.act(Action.Go(Page.FILES))
        await("native list") { !ui.loading && ui.more }
        val previous = ui.items.first()
        model.act(Action.Refresh)
        model.act(Action.SelectAll(false))
        assertFalse("a pending refresh owns the page until delivery", ui.selecting)
        await("manual refresh finished") { !ui.loading && ui.items.firstOrNull() !== previous }
        model.act(Action.SelectAll(false))
        await("selection on fresh page") { !ui.selecting && ui.selected.size == 81 }
    }

    @Config(shadows = [ListingDatabase::class, ListingFileIdentity::class])
    @Test fun aBurstOfSameFolderEventsBoundsDisplayChecksWhileAnOldIndexIsBusy() {
        loadPage()
        val events = org.robolectric.util.ReflectionHelpers
            .getField<kotlinx.coroutines.flow.MutableSharedFlow<Set<File>>>(app.sync, "_directoryChanges")
        org.robolectric.util.ReflectionHelpers.setField(model, "visible", true)
        val victim = ui.items.last()
        val sentinel = ui.items.first()
        assertTrue(sentinel.identity.isNotBlank())
        val hits = java.util.concurrent.atomic.AtomicInteger()
        ListingFileIdentity.onVisibleStat = { if (it.path == sentinel.path) hits.incrementAndGet() }
        val started = CountDownLatch(1)
        ListingDatabase.observe = { _, _ ->
            started.countDown()
            check(release.await(45, TimeUnit.SECONDS))
        }
        assertTrue(File(victim.path).delete())
        repeat(20) {
            assertTrue(events.tryEmit(setOf(File(ui.path))))
            main.idle()
        }
        main.idleFor(110, TimeUnit.MILLISECONDS)
        assertTrue("the replacement index read is suspended", started.await(15, TimeUnit.SECONDS))
        await("stale result leaves before SQLite is released") { ui.items.none { it.path == victim.path } }
        assertTrue(ui.items.any { it.path == sentinel.path })
        assertEquals("one real lstat for a burst in a single refresh window", 1, hits.get())
        release.countDown()
        await("coherent fresh page") { !ui.loading && ui.items.none { it.path == victim.path } }
        assertTrue(ui.items.any { it.path == sentinel.path })
    }

    @Test fun coalescedDirectoryEventKeepsOneManualRefreshProofOnlyForItsFolder() {
        model.act(Action.Go(Page.FILES))
        await("native first page") { !ui.loading && ui.more && ui.items.size == 72 }
        // Deliver a watcher callback through the real flow before the paused
        // main looper reaches the local refresh deadline.
        val events = org.robolectric.util.ReflectionHelpers
            .getField<kotlinx.coroutines.flow.MutableSharedFlow<Set<File>>>(app.sync, "_directoryChanges")
        org.robolectric.util.ReflectionHelpers.setField(model, "visible", true)
        fun changes() {
            assertTrue(events.tryEmit(setOf(File(ui.path))))
            main.idle()
        }
        fun proofs() = org.robolectric.shadows.ShadowLog.getLogsForTag("WFRefresh").size
        val before = proofs()
        val previous = ui.listingGeneration
        model.act(Action.Refresh)
        changes()
        await("coalesced native refresh") { !ui.loading && ui.listingGeneration != previous }
        assertEquals(before + 1, proofs())
        val fresh = ui.listingGeneration
        changes()
        await("watcher alone") { !ui.loading && ui.listingGeneration != fresh }
        assertEquals(before + 1, proofs())
        val child = File(ui.path, "other").apply { assertTrue(mkdir()) }
        model.act(Action.Refresh)
        model.act(Action.Browse(child.path))
        await("different directory") { !ui.loading && ui.path == child.path && ui.items.isEmpty() }
        assertEquals(before + 1, proofs())
    }

    private fun failedRefreshThenWatcher(failure: Exception) {
        model.act(Action.Go(Page.FILES))
        await("native first page") { !ui.loading && ui.more && ui.items.size == 72 }
        val events = org.robolectric.util.ReflectionHelpers
            .getField<kotlinx.coroutines.flow.MutableSharedFlow<Set<File>>>(app.sync, "_directoryChanges")
        org.robolectric.util.ReflectionHelpers.setField(model, "visible", true)
        fun proofs() = org.robolectric.shadows.ShadowLog.getLogsForTag("WFRefresh").size
        val before = proofs()
        val previous = ui.listingGeneration
        // Fail at the delivery boundary after the real directory enumeration.
        // The later watcher is independent because the error is already visible.
        observeNative = true
        ListingDatabase.observe = { signal, offset ->
            reads.add(signal to offset)
            throw failure
        }
        model.act(Action.Refresh)
        await("manual refresh terminated") { !ui.loading && ui.error != null && ui.items.isEmpty() }
        ListingDatabase.observe = null
        assertEquals(listOf(0), reads.map { it.second })
        assertEquals(previous, ui.listingGeneration)
        assertEquals(before, proofs())
        assertTrue(events.tryEmit(setOf(File(ui.path))))
        await("independent watcher recovered the directory") {
            !ui.loading && ui.error == null && ui.listingGeneration != previous && ui.items.size == 72
        }
        assertEquals("a watcher must not claim a failed manual refresh", before, proofs())
        val recovered = ui.listingGeneration
        model.act(Action.Refresh)
        await("fresh manual retry") { !ui.loading && ui.error == null && ui.listingGeneration != recovered }
        assertEquals(before + 1, proofs())
    }

    @Test fun failedManualRefreshCannotLendItsProofToALaterWatcher() =
        failedRefreshThenWatcher(java.io.IOException("synthetic read failure"))

    @Test fun cancelledManualRefreshCannotLendItsProofToALaterWatcher() =
        failedRefreshThenWatcher(kotlinx.coroutines.CancellationException("synthetic interrupted read"))

    @Test fun moreDuringRefreshCannotStealThePendingRead() {
        model.act(Action.Go(Page.FILES))
        await("native first page") { !ui.loading && ui.more && ui.items.size == 72 }
        val previous = ui.listingGeneration
        // The main looper is paused. Deliver a queued end-of-list callback
        // before the refresh coalescing window can start the new read.
        model.act(Action.Refresh)
        model.act(Action.More)
        await("fresh native listing") { !ui.loading && ui.listingGeneration != previous }
        assertEquals("only the manual refresh may replace the first page", 72, ui.items.size)
        assertTrue(ui.more)
        model.act(Action.More)
        await("append after refresh") { !ui.loading && !ui.more && ui.items.size == 81 }
    }

    @Test fun equalNativeSnapshotDoesNotRetainOlderActionInstances() {
        val folder = File(ui.path, "single").apply { assertTrue(mkdir()) }
        File(folder, "only.txt").apply { writeText("synthetic"); setLastModified(System.currentTimeMillis() - 60_000) }
        model.act(Action.Browse(folder.path))
        await("small native directory") { !ui.loading && ui.items.size == 1 }
        val previous = ui.items.single()
        model.act(Action.Refresh)
        await("even an equal refreshed list must retire old callbacks") {
            !ui.loading && ui.items.singleOrNull()?.let { it !== previous } == true
        }
        assertNotSame(previous, ui.items.single())
        assertTrue(previous.sameActionTarget(ui.items.single()))
    }

    @Test fun unchangedHomeRowsDoNotRescheduleTheSameDirectoryOnTimestampPrecisionDifferences() {
        val row = ui.items.first()
        val path = File(row.path)
        val volumes = Volumes.list(app)
        val facts = requireNotNull(com.wangfind.android.storage.Boundaries.stat(path))
        assertEquals(facts.modified, row.modified)
        val repair = runBlocking {
            com.wangfind.android.storage.staleParents(listOf(row), volumes) { true }
        }
        assertTrue("unchanged lstat=${facts.modified} nio=${path.lastModified()}", repair.isEmpty())
    }

    @Test fun filesRefreshReadsOnlyQuarkArchiveDirectChildren() {
        val root = File(ui.path)
        val folder = File(root, "QuarkArchive").apply { assertTrue(mkdir()) }
        val deep = File(folder, "nested").apply { assertTrue(mkdir()) }
        val outside = File(root, "unrelated").apply { assertTrue(mkdir()) }
        val old = System.currentTimeMillis() - 60_000
        repeat(13) { i -> File(folder, "item-$i.txt").apply { writeText("synthetic"); setLastModified(old) } }
        // Exactly 7,189 irrelevant files: they must not be counted by this local
        // request. Use only the temporary synthetic volume, no external user files.
        repeat(7189) { i ->
            File(if (i % 2 == 0) deep else outside, "unrelated-$i.txt").createNewFile()
        }
        model.act(Action.Browse(folder.path))
        await("14 current children") { ui.page == Page.FILES && !ui.loading && ui.items.size == 14 }
        val before = app.sync.lastLocalScan.value?.sequence ?: 0L
        val stamp = folder.lastModified()
        val deleted = File(folder, "item-0.txt")
        assertTrue(deleted.delete())
        val created = File(folder, "new.txt").apply { writeText("new synthetic"); setLastModified(old) }
        assertTrue(folder.setLastModified(stamp))
        // This is the same dispatcher invoked by the Files toolbar refresh.
        model.act(Action.Refresh)
        await("local refresh audit and visible changes") {
            !ui.loading && ui.items.size == 14 && ui.items.none { it.path == deleted.path } &&
                ui.items.any { it.path == created.path } &&
                (app.sync.lastLocalScan.value?.sequence ?: 0L) > before
        }
        val audit = requireNotNull(app.sync.lastLocalScan.value)
        assertEquals("one directory, no recursion", 1, audit.directories)
        assertEquals("only its direct children", 14L, audit.entries)
    }

    @Config(shadows = [ListingDatabase::class, ListingFileIdentity::class])
    @Test fun committedTrashRetiresAnOutstandingNativeReadAndRejectsAnOldAction() {
        model.act(Action.Go(Page.FILES))
        await("directory ready") { !ui.loading && ui.more }
        val removed = ui.items.first()
        assertTrue(removed.identity.isNotBlank())
        observeNative = true
        holdFirstRead(Action.More)
        assertTrue(app.tasks.submit(Command.Files(Op.TRASH, listOf(removed))))
        // Even with the previous real directory read held, the old item has
        // physically moved and the old page may no longer publish it.
        await("commit removes the old row before releasing the snapshot") {
            !File(removed.path).exists() && firstSignal.isCanceled &&
                ui.items.none { it.path == removed.path }
        }
        val replacement = File(removed.path)
        replacement.writeText("replacement contents: not the old object")
        assertTrue(replacement.setLastModified(System.currentTimeMillis() - 60_000))
        release.countDown()
        model.act(Action.Refresh)
        await("native replacement visible") {
            !ui.loading && ui.items.any { it.path == replacement.path && it.size == replacement.length() }
        }
        // A delayed menu callback carries the old version. It must not delete
        // a newly created file at the same path, even after the new row appeared.
        val jobs = app.tasks.rows.value.size
        model.act(Action.Do(Op.TRASH, listOf(removed)))
        assertEquals(jobs, app.tasks.rows.value.size)
        assertEquals("replacement contents: not the old object", replacement.readText())
    }

    @Config(shadows = [ListingDatabase::class, ListingFileIdentity::class])
    @Test fun onlyTheSameGrantCanRenameTheCapturedSearchFileAfterReordering() {
        model.act(Action.Search("ticket"))
        await("indexed ticket") { !ui.loading && ui.items.singleOrNull()?.name == "ticket.txt" }
        val generation = ui.listingGeneration
        val original = ui.items.single()
        assertTrue(original.id > 0 && original.identity.isNotBlank())
        val source = File(original.path)
        val target = File(source.parentFile, "renamed-ticket.txt")
        val oldPrompt = Panel.Name(Naming.RENAME, listOf(original))

        // Reorder the same SQLite match without rescanning or changing any file facts.
        ListingDatabase.observe = { signal, offset -> reads.add(signal to offset) }
        model.act(Action.Order(Sort.NAME))
        await("fresh search snapshot") {
            !ui.loading && ui.sort == Sort.NAME && ui.listingGeneration > generation && ui.items.size == 1
        }
        assertTrue(reads.any { it.second == 0 })
        val current = ui.items.single()
        assertEquals(original, current)
        assertNotSame(original, current)

        val messages = mutableListOf<String>()
        val feedback = model.viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            model.events.collect { if (it is Event.Message) messages.add(it.text) }
        }
        model.actFrom(ui.accessSession - 1, oldPrompt.toAction(target.name))
        main.idle()
        feedback.cancel()
        assertTrue("存储授权或设备已变化，请重新选择" in messages)
        assertTrue("stale confirmation must not enqueue a rename", app.tasks.rows.value.isEmpty())
        assertEquals("synthetic", source.readText())
        assertFalse(target.exists())

        // Same session, same physical file. The original prompt remains valid after sorting.
        model.actFrom(ui.accessSession, oldPrompt.toAction(target.name))
        await("rename finished") { app.tasks.rows.value.singleOrNull()?.running == false }
        assertEquals("重命名 完成", app.tasks.rows.value.single().status)
        assertFalse(source.exists())
        assertEquals("synthetic", target.readText())
    }

    private fun indexedMatches(query: String, expected: List<File>): List<Entry> {
        model.act(Action.Search(query))
        await("indexed results for $query") {
            ui.page == Page.SEARCH && !ui.loading && ui.items.size == expected.size
        }
        val rows = ui.items
        assertFalse(ui.more)
        assertEquals(expected.map { it.path }.toSet(), rows.map { it.path }.toSet())
        val stored = runBlocking { app.index.lookup(expected.map { it.path }) }
        for (row in rows) {
            val facts = requireNotNull(Boundaries.stat(File(row.path)))
            assertEquals(stored.getValue(row.path), row)
            assertTrue(row.id > 0 && row.identity.isNotBlank() && !row.dir && !row.pending)
            assertEquals(ui.path, row.root)
            assertEquals(facts.identity, row.identity)
            assertEquals(facts.modified, row.modified)
            assertEquals(facts.bytes, row.size)
        }
        return rows
    }

    private fun trashSearchSelectionAndRestore(selected: List<Entry>) {
        val paths = selected.map { it.path }.toSet()
        val kept = ui.items.map { it.path }.toSet() - paths
        model.act(Action.Select(paths))
        assertEquals(paths, ui.selected)
        val chosen = ui.items.filter { it.path in ui.selected }
        assertEquals(selected, chosen)
        selected.zip(chosen).forEach { (before, now) -> assertSame(before, now) }
        model.act(Action.Do(Op.TRASH, chosen))
        assertEquals("移入回收站", app.tasks.rows.value.single().title)
        await("search trash task") { !app.tasks.rows.value.single().running }
        val count = if (chosen.size == 1) "" else " · ${chosen.size} 项"
        assertEquals("移入回收站 完成$count", app.tasks.rows.value.single().status)
        await("only unselected search results remain") {
            ui.selected.isEmpty() && !ui.loading && ui.items.map { it.path }.toSet() == kept
        }
        assertTrue(paths.none { File(it).exists() })
        assertTrue(runBlocking { app.index.lookup(paths.toList()) }.isEmpty())
        model.act(Action.Go(Page.TRASH))
        await("receipts") { !ui.loading && ui.page == Page.TRASH && ui.items.size == paths.size }
        val receipts = ui.items
        assertEquals(paths, receipts.map { it.evidence }.toSet())
        assertTrue(receipts.all { it.identity == it.path })
        model.act(Action.Do(Op.RESTORE, receipts))
        await("restore task") { app.tasks.rows.value.size == 2 && app.tasks.rows.value.none { it.running } }
        assertEquals("还原 完成$count", app.tasks.rows.value.first().status)
        await("receipts retired") { !ui.loading && ui.items.isEmpty() }
        assertTrue(paths.all { File(it).isFile })
    }

    @Config(shadows = [ListingDatabase::class, ListingFileIdentity::class])
    @Test fun searchTrashOneOfFiftyFiveLargeFilesAndRestore() {
        val size = 101L * 1024 * 1024
        val large = List(55) { number ->
            File(ui.path, "sparse-$number.bin").apply {
                RandomAccessFile(this, "rw").use {
                    it.setLength(size + number)
                    it.writeInt(number)
                    it.seek(it.length() - 1)
                    it.write(127)
                }
                assertTrue(setLastModified(System.currentTimeMillis() - 60_000))
            }
        }
        reconcile()
        main.idleFor(1600, TimeUnit.MILLISECONDS)
        reconcile()
        val items = indexedMatches("size:>100MB", large)
        val chosen = items.single { it.path == large[27].path }
        trashSearchSelectionAndRestore(listOf(chosen))
        large.forEachIndexed { number, file ->
            RandomAccessFile(file, "r").use {
                assertEquals(size + number, it.length())
                assertEquals(number, it.readInt())
                it.seek(it.length() - 1)
                assertEquals(127, it.read())
            }
        }
    }

    @Config(shadows = [ListingDatabase::class, ListingFileIdentity::class])
    @Test fun searchTrashSameNamesAcrossDirectoriesAndRestoreEachPayload() {
        val parents = listOf("east", "west").map { File(ui.path, it).apply { assertTrue(mkdir()) } }
        ListingFileIdentity.childrenOf = parents.toSet()
        try {
            val group = parents.map { parent ->
                File(parent, "tripreport.txt").apply {
                    writeText("synthetic ${parent.name}")
                    assertTrue(setLastModified(System.currentTimeMillis() - 60_000))
                }
            }
            reconcile()
            main.idleFor(1600, TimeUnit.MILLISECONDS)
            reconcile()
            val items = indexedMatches("tripreport", group)
            assertEquals(2, items.map { it.identity }.toSet().size)
            trashSearchSelectionAndRestore(items)
            for (file in group) assertEquals("synthetic ${file.parentFile!!.name}", file.readText())
        } finally {
            ListingFileIdentity.childrenOf = emptySet()
        }
    }

    @Config(shadows = [ListingDatabase::class, ListingFileIdentity::class])
    @Test fun searchTrashRejectsOldSessionAndRevokedGrantBeforeEnqueue() {
        val source = File(ui.path, "ticket.txt")
        val before = indexedMatches("ticket", listOf(source))
        val generation = ui.listingGeneration
        model.act(Action.Order(Sort.NAME))
        await("reissued ticket") { !ui.loading && ui.listingGeneration > generation && ui.items.size == 1 }
        val fresh = ui.items
        assertEquals(before, fresh)
        assertNotSame(before.single(), fresh.single())
        model.actFrom(ui.accessSession - 1, Action.Do(Op.TRASH, before))
        assertTrue(app.tasks.rows.value.isEmpty())
        assertEquals("synthetic", source.readText())
        shadowOf(requireNotNull(app.getSystemService(AppOpsManager::class.java))).setMode(
            "android:manage_external_storage", app.applicationInfo.uid, app.packageName, AppOpsManager.MODE_IGNORED
        )
        assertFalse(Volumes.granted(app))
        app.storageGrants.changed(app.packageName)
        model.act(Action.Do(Op.TRASH, fresh))
        main.idle()
        assertFalse(ui.granted)
        assertTrue(app.tasks.rows.value.isEmpty())
        assertEquals("synthetic", source.readText())
    }

    @Config(shadows = [ListingDatabase::class, ListingFileIdentity::class])
    @Test fun searchTrashRejectsSameLengthSameTimeReplacementAtExecution() {
        val source = File(ui.path, "ticket.txt")
        val selected = indexedMatches("ticket", listOf(source))
        val held = File(files.root, "held.txt")
        Files.move(source.toPath(), held.toPath())
        source.writeText("different")
        assertTrue(source.setLastModified(selected.single().modified))
        val facts = requireNotNull(Boundaries.stat(source))
        assertEquals(selected.single().size, facts.bytes)
        assertEquals(selected.single().modified, facts.modified)
        assertNotEquals(selected.single().identity, facts.identity)
        model.act(Action.Do(Op.TRASH, selected))
        await("replacement rejected") { app.tasks.rows.value.singleOrNull()?.running == false }
        assertEquals("文件已被替换或修改，请重新选择", app.tasks.rows.value.single().status)
        assertEquals("different", source.readText())
        assertEquals("synthetic", held.readText())
    }

    private fun prepareTrashPages(count: Int): FileOps {
        val volume = File(ui.path)
        val ops = FileOps(listOf(volume), File(app.filesDir, "recovery"))
        repeat(count) { index ->
            ops.trash(File(volume, "recycled-$index.txt").apply { writeText("synthetic") })
        }
        return ops
    }

    @Test fun trashSelectAllEnumeratesAllThreePagesOnlyOnce() {
        val count = 145
        prepareTrashPages(count)
        val application = app
        val base = application.baseContext
        val scans = AtomicInteger()
        // Each trash read resolves the private recovery directory once before
        // listing every slot. Count that lookup without changing the actual I/O.
        val observed = object : ContextWrapper(base) {
            override fun getFilesDir(): File {
                if (Thread.currentThread().stackTrace.any { it.className == MainModel::class.java.name }) {
                    scans.incrementAndGet()
                }
                return super.getFilesDir()
            }
        }
        ReflectionHelpers.setField(application, "mBase", observed)
        try {
            model.act(Action.Go(Page.TRASH))
            await("first trash page") { ui.page == Page.TRASH && !ui.loading && ui.items.size == 72 && ui.more }
            assertEquals("one scan to open the first page", 1, scans.getAndSet(0))
            val chosen = setOf(ui.items.first().path)
            model.act(Action.Select(chosen))
            model.act(Action.SelectAll(invert = false))
            await("all three trash pages") { !ui.selecting }
            assertEquals(count, ui.items.size)
            assertEquals(count, ui.selected.size)
            assertEquals(ui.items.map { it.path }.toSet(), ui.selected)
            assertFalse(ui.more)
            println("WF_TRASH_SELECT slots=$count scans=${scans.get()} slotVisits=${scans.get() * count}")
            assertEquals("one scan for the entire selection", 1, scans.get())
        } finally {
            ReflectionHelpers.setField(application, "mBase", base)
        }
    }

    @Test fun trashSelectAllRejectsAnOffsetThatLostAnAlreadyDisplayedSlot() {
        val ops = prepareTrashPages(73)
        model.act(Action.Go(Page.TRASH))
        await("first trash page") { ui.page == Page.TRASH && !ui.loading && ui.items.size == 72 && ui.more }
        val page = ui.items
        val chosen = setOf(page.first().path)
        model.act(Action.Select(chosen))
        assertEquals(chosen, ui.selected)
        // A second window restores another visible row. Reading just offset 72
        // would silently retain the old slot and miss the last remaining one.
        val restored = ops.restore(page.last().path)
        val live = ops.listTrash().map { it.id }.toSet()
        assertEquals(72, live.size)
        assertFalse(page.last().path in live)
        model.act(Action.SelectAll(invert = false))
        assertTrue(ui.selecting)
        await("stale trash page rejected") { !ui.selecting }
        assertEquals("synthetic", restored.readText())
        assertEquals("selected=${ui.selected.size} stale=${(ui.selected - live).size}", chosen, ui.selected)
        assertEquals(page, ui.items)
        assertTrue(ui.more)
    }

    @Test fun trashSelectAllInvertsRestoreOnlyRowsOnlyWhileTheirPayloadsStillMatch() {
        prepareTrashPages(73)
        val receipts = File(app.filesDir, "recovery").toPath()
        Files.move(receipts, receipts.resolveSibling("held-recovery"))
        model.act(Action.Go(Page.TRASH))
        await("restore-only page") { ui.page == Page.TRASH && !ui.loading && ui.items.size == 72 && ui.more }
        assertTrue(ui.items.all { it.identity == "lost" })
        val chosen = setOf(ui.items.first().path)
        model.act(Action.Select(chosen))
        val data = File(ui.path, "$TRASH/${ui.items.last().path}/data").toPath()
        val held = Files.move(data, files.root.toPath().resolve("held-payload"))
        Files.write(data, Files.readAllBytes(held))
        Files.setLastModifiedTime(data, Files.getLastModifiedTime(held))
        model.act(Action.SelectAll(invert = true))
        assertTrue(ui.selecting)
        await("inversion refused after replacement") { !ui.selecting }
        assertEquals(chosen, ui.selected)
        assertTrue(ui.more)
        Files.delete(data)
        Files.move(held, data)
        model.act(Action.SelectAll(invert = true))
        await("inverted unchanged restore-only rows") { !ui.selecting }
        assertEquals(73, ui.items.size)
        assertEquals(ui.items.map { it.path }.toSet() - chosen, ui.selected)
        assertFalse(ui.more)
    }

    private fun trashTicketForPurge(): Entry {
        val source = File(ui.path, "ticket.txt")
        model.act(Action.Do(Op.TRASH, indexedMatches("ticket", listOf(source))))
        await("ticket in trash") { app.tasks.rows.value.singleOrNull()?.running == false }
        assertEquals("移入回收站 完成", app.tasks.rows.value.single().status)
        assertFalse(source.exists())
        model.act(Action.Go(Page.TRASH))
        await("verified ticket receipt") { ui.page == Page.TRASH && !ui.loading && ui.items.size == 1 }
        val receipt = ui.items.single()
        assertEquals(source.path, receipt.evidence)
        assertEquals(receipt.path, receipt.identity)
        val slot = File(ui.path, "$TRASH/${receipt.path}")
        assertEquals("synthetic", File(slot, "data").readText())
        assertArrayEquals(File(slot, "origin.txt").readBytes(),
            File(app.filesDir, "recovery/${receipt.path}.txt").readBytes())
        return receipt
    }

    @Config(shadows = [ListingDatabase::class, ListingFileIdentity::class])
    @Test fun twoRestoreTapsFromOneSelectedFooterEnqueueOnlyOneTicket() {
        val receipt = trashTicketForPurge()
        model.act(Action.Select(setOf(receipt.path), receipt))
        val footer = ui
        assertEquals(setOf(receipt.path), footer.selected)
        val restore = Action.Do(Op.RESTORE, listOf(receipt))
        repeat(2) { model.actFrom(footer.accessSession, restore, footer) }
        assertTrue(ui.selected.isEmpty())
        await("restore jobs finished") { app.tasks.rows.value.none { it.running } }
        assertEquals("one trash job and one restore job", 2, app.tasks.rows.value.size)
        assertEquals("synthetic", File(receipt.evidence).readText())
        assertFalse(File(ui.path, "$TRASH/${receipt.path}").exists())
    }

    @Config(shadows = [ListingDatabase::class, ListingFileIdentity::class])
    @Test fun abandonedRestoreFooterCannotConsumeANewerSelection() {
        prepareTrashPages(2)
        model.act(Action.Go(Page.TRASH))
        await("two intact receipts") { ui.page == Page.TRASH && !ui.loading && ui.items.size == 2 }
        val (old, next) = ui.items
        val jobs = app.tasks.rows.value
        model.act(Action.Select(setOf(old.path), old))
        val footer = ui
        assertEquals(setOf(old.path), footer.selected)
        model.act(Action.Select(setOf(next.path), next))
        assertEquals(setOf(next.path), ui.selected)
        model.actFrom(footer.accessSession, Action.Do(Op.RESTORE, listOf(old)), footer)
        assertEquals(setOf(next.path), ui.selected)
        assertEquals(jobs, app.tasks.rows.value)
        assertTrue(File(ui.path, "$TRASH/${old.path}/data").exists())
        assertTrue(File(ui.path, "$TRASH/${next.path}/data").exists())
    }

    @Config(shadows = [ListingDatabase::class, ListingFileIdentity::class])
    @Test fun trashPurgeRemovesOnlyTheConfirmedTicketAndItsReceipts() {
        val receipt = trashTicketForPurge()
        val slot = File(ui.path, "$TRASH/${receipt.path}")
        val local = File(app.filesDir, "recovery/${receipt.path}.txt")
        model.act(Action.Do(Op.PURGE, listOf(receipt)))
        await("confirmed purge finished") { app.tasks.rows.value.size == 2 && app.tasks.rows.value.none { it.running } }
        assertEquals("永久删除 完成", app.tasks.rows.value.first().status)
        await("purged receipt retired") { ui.page == Page.TRASH && !ui.loading && ui.items.isEmpty() }
        assertFalse(slot.exists())
        assertFalse(local.exists())
        assertFalse(File(receipt.evidence).exists())
        assertEquals("synthetic", File(ui.path, "harbor-0.txt").readText())
    }

    @Config(shadows = [ListingDatabase::class, ListingFileIdentity::class])
    @Test fun trashPurgeDeniedAfterRevocationPreservesPayloadAndBothReceipts() {
        val receipt = trashTicketForPurge()
        val slot = File(ui.path, "$TRASH/${receipt.path}")
        val local = File(app.filesDir, "recovery/${receipt.path}.txt")
        val proof = local.readBytes()
        val jobs = app.tasks.rows.value
        shadowOf(requireNotNull(app.getSystemService(AppOpsManager::class.java))).setMode(
            "android:manage_external_storage", app.applicationInfo.uid, app.packageName, AppOpsManager.MODE_IGNORED
        )
        assertFalse(Volumes.granted(app))
        app.storageGrants.changed(app.packageName)
        model.act(Action.Do(Op.PURGE, listOf(receipt)))
        main.idle()
        assertFalse(ui.granted)
        assertTrue(ui.items.isEmpty())
        assertEquals(jobs, app.tasks.rows.value)
        assertEquals("synthetic", File(slot, "data").readText())
        assertArrayEquals(proof, File(slot, "origin.txt").readBytes())
        assertArrayEquals(proof, local.readBytes())
    }

    @Config(shadows = [ListingDatabase::class, ListingFileIdentity::class])
    @Test fun searchTrashUnrelatedRevisionKeepsTheConfirmedFileAction() {
        val source = File(ui.path, "ticket.txt")
        val before = indexedMatches("ticket", listOf(source)).single()
        val generation = ui.listingGeneration
        reconcile()
        await("unrelated search revision published") { !ui.loading && ui.listingGeneration > generation }
        assertNotSame(before, ui.items.single())
        assertTrue(before.sameActionTarget(ui.items.single()))
        model.actFrom(ui.accessSession, Action.Do(Op.TRASH, listOf(before)))
        await("delete after background refresh") { app.tasks.rows.value.singleOrNull()?.running == false }
        assertEquals("移入回收站 完成", app.tasks.rows.value.single().status)
        assertFalse(source.exists())
        model.act(Action.Go(Page.TRASH))
        await("receipt") { !ui.loading && ui.items.singleOrNull()?.evidence == source.path }
        val receipt = ui.items.single()
        model.act(Action.Refresh)
        await("new receipt objects") { !ui.loading && ui.items.singleOrNull()?.let { it !== receipt } == true }
        model.actFrom(ui.accessSession, Action.Do(Op.RESTORE, listOf(receipt)))
        await("restore from older snapshot") { app.tasks.rows.value.size == 2 && !app.tasks.rows.value.first().running }
        assertEquals("还原 完成", app.tasks.rows.value.first().status)
        assertEquals("synthetic", source.readText())
    }

    @Config(shadows = [ListingDatabase::class, ListingFileIdentity::class])
    @Test fun trashPurgeUnrelatedRevisionDoesNotReloadReceipts() {
        val receipt = trashTicketForPurge()
        val generation = ui.listingGeneration
        reconcile()
        // Let asynchronous IO publish. No listing may be scheduled by this revision.
        repeat(8) {
            main.idleFor(160, TimeUnit.MILLISECONDS)
            runBlocking { delay(25) }
        }
        assertSame(receipt, ui.items.single())
        assertEquals(generation, ui.listingGeneration)
    }

    @Test fun everyEmissionRetiresThePreviousQuery() {
        loadPage()
        switchCriteria(Action.Search("ticket")) { it.query == "ticket" }
    }

    @Config(shadows = [ListingDatabase::class, ListingFileIdentity::class])
    @Test fun selectedIndexedTargetsSurviveRefreshOrderingAndLeavingThePage() {
        loadPage()
        val original = ui.items.first { it.identity.isNotBlank() }
        model.act(Action.Select(setOf(original.path)))
        model.act(Action.Refresh)
        await("refresh selected search") { !ui.loading && ui.items.isNotEmpty() }
        assertEquals(setOf(original.path), ui.selected)
        model.act(Action.Order(Sort.NAME))
        await("sort selected search") { !ui.loading && ui.sort == Sort.NAME }
        assertEquals(setOf(original.path), ui.selected)
        model.act(Action.More)
        await("append selected search") { !ui.loading && ui.items.size == 80 }
        val last = ui.items.last()
        assertTrue(last.identity.isNotBlank())
        val both = setOf(last.path, ui.items.first().path)
        assertEquals(2, both.size)
        model.act(Action.Select(both))
        model.act(Action.Refresh)
        await("refresh both pages") { !ui.loading && ui.items.size >= 72 }
        assertEquals(both, ui.selected)
        model.act(Action.Search("ticket"))
        await("new search explicitly retires previous choice") { !ui.loading && ui.items.size == 1 }
        assertTrue(ui.selected.isEmpty())
    }

    @Test fun filterOrderAndHiddenChangesAlsoRetireThePreviousPage() {
        loadPage()
        val filter = Filter(kind = ui.items.first().kind)
        switchCriteria(Action.ApplyFilter(filter)) { it.filter == filter }
        await("filter") { !ui.loading && ui.items.size == 72 }
        switchCriteria(Action.Order(Sort.NAME)) { it.sort == Sort.NAME }
        await("order") { !ui.loading && ui.items.size == 72 }
        val hidden = !ui.showHidden
        switchCriteria(Action.ToggleHidden) { it.showHidden == hidden }
    }

    @Test fun homeNeverPublishesNewFiltersOrOrderWithStaleFiles() {
        await("home") { !ui.loading && ui.page == Page.HOME && ui.items.size == 72 && ui.more }
        val filter = Filter(kind = ui.items.first().kind)
        switchCriteria(Action.ApplyFilter(filter)) { it.filter == filter }
        await("home filter") { !ui.loading && ui.items.size == 72 }
        switchCriteria(Action.Order(Sort.NAME)) { it.sort == Sort.NAME }
        await("home order") { !ui.loading && ui.items.size == 72 }
        val hidden = !ui.showHidden
        switchCriteria(Action.ToggleHidden) { it.showHidden == hidden }
    }

    @Test fun directoryNeverPublishesNewOrderOrVisibilityWithOldSelection() {
        model.act(Action.Go(Page.FILES))
        await("folder") { !ui.loading && ui.page == Page.FILES && ui.items.size == 72 && ui.more }
        switchCriteria(Action.Order(Sort.NEWEST)) { it.sort == Sort.NEWEST }
        await("folder order") { !ui.loading && ui.items.size == 72 }
        val hidden = !ui.showHidden
        switchCriteria(Action.ToggleHidden) { it.showHidden == hidden }
    }

    @Test fun repeatedRevisionsAllowThePageToFinishAndRefreshOnlyOnce() {
        val first = runBlocking { app.index.search("harbor", Sort.NEWEST, 73).first() }
        holdFirstRead()
        repeat(3) {
            if (it == 2) {
                assertTrue(File(first.path).delete())
                runBlocking { app.index.forget(first.path) }
            }
            reconcile()
        }
        assertFalse("first SQLite read cancelled after ${reads.size} starts", firstSignal.isCanceled)
        assertEquals(1, reads.size)
        release.countDown()
        await("latest revision applied") {
            reads.size >= 2 && !ui.loading && ui.items.size == 72 && ui.items.none { it.path == first.path }
        }
        main.idleFor(200, TimeUnit.MILLISECONDS)
        assertEquals(listOf(0, 0), reads.map { it.second })
        assertTrue(reads.none { it.first.isCanceled })
    }

    @Test fun aRevisionAlreadyCoveredByAnExplicitReadDoesNotRestartIt() {
        reconcile(flush = false)
        holdFirstRead()
        main.idleFor(110, TimeUnit.MILLISECONDS)
        assertFalse("covered revision cancelled SQLite", firstSignal.isCanceled)
        release.countDown()
        await("same revision") { !ui.loading && ui.items.size == 72 }
        main.idleFor(200, TimeUnit.MILLISECONDS)
        assertEquals(1, reads.size)
    }

    @Test fun identicalInputDoesNotRestartTheSameRead() {
        holdFirstRead()
        model.act(Action.Search("harbor"))
        assertFalse(firstSignal.isCanceled)
        release.countDown()
        await("finished") { !ui.loading && ui.items.size == 72 }
        assertEquals(1, reads.size)
    }

    @Test fun newerInputCancelsImmediatelyAndCoversAnyWaitingRevision() {
        holdFirstRead()
        reconcile()
        model.act(Action.Search("ticket"))
        assertTrue(firstSignal.isCanceled)
        assertTrue(ui.loading && ui.items.isEmpty())
        release.countDown()
        await("new input") { !ui.loading && ui.items.singleOrNull()?.name == "ticket.txt" }
        main.idleFor(200, TimeUnit.MILLISECONDS)
        assertEquals(2, reads.size)
    }

    @Test fun aGrantNotificationRetiresTheReadAndAnyWaitingRevision() {
        holdFirstRead()
        reconcile()
        app.storageGrants.changed(app.packageName)
        main.idle()
        assertTrue(firstSignal.isCanceled)
        release.countDown()
        main.idleFor(200, TimeUnit.MILLISECONDS)
        assertFalse(ui.granted)
        assertTrue(ui.items.isEmpty() && ui.hints.isEmpty())
        assertEquals(1, reads.size)
    }

    @Test fun closingTheModelCancelsTheReadAndAnyWaitingRevision() {
        holdFirstRead()
        reconcile()
        model.viewModelScope.cancel()
        assertTrue(firstSignal.isCanceled)
        release.countDown()
        main.idleFor(200, TimeUnit.MILLISECONDS)
        assertEquals(1, reads.size)
    }

    @Test fun pendingRevisionsRespectPaginationAndSelection() {
        loadPage()
        val chosen = setOf(ui.items.first().path)
        holdFirstRead(Action.More)
        reconcile()
        assertFalse("append cancelled", firstSignal.isCanceled)
        model.act(Action.Select(chosen))
        release.countDown()
        await("append") { !ui.loading && ui.items.size == 80 }
        assertFalse(ui.more)
        assertEquals(chosen, ui.selected)
        assertEquals(listOf(72), reads.map { it.second })
        model.act(Action.Select(emptySet()))
        await("refresh after selection") { ui.more && ui.items.size == 72 }
        model.act(Action.More)
        await("append after refresh") { !ui.loading && ui.items.size == 80 }
        assertEquals(80, ui.items.distinctBy { it.path }.size)
        assertEquals(listOf(72, 0, 72), reads.map { it.second })
    }

    @Config(shadows = [ListingDatabase::class, ListingFileIdentity::class])
    @Test fun verifiedSearchWindowRetainsDepthAndDropsRemovedRowsAfterAnIndexRevision() {
        loadPage()
        model.act(Action.More)
        await("complete two pages") { !ui.loading && !ui.more && ui.items.size == 80 }
        val prior = ui.items.map { it.path }
        assertTrue(ui.items.all { it.identity.isNotBlank() })
        val removed = prior[17]
        val initial = ui.listingGeneration
        assertTrue(File(removed).delete())
        runBlocking { app.index.forget(removed) }
        reconcile()
        await("passive refresh of identified rows") { !ui.loading && ui.listingGeneration > initial }
        assertFalse(ui.more)
        assertEquals(prior - removed, ui.items.map { it.path })
        assertEquals(79, ui.items.distinctBy { it.path }.size)
    }

    @Test fun aQuietReadAlsoFinishesBeforeAnotherRevisionIsApplied() {
        loadPage()
        val removed = ui.items.first().path
        holdRead { reconcile() }
        assertTrue(File(removed).delete())
        runBlocking { app.index.forget(removed) }
        repeat(2) { reconcile() }
        assertFalse(firstSignal.isCanceled)
        assertEquals(1, reads.size)
        release.countDown()
        await("quiet follow-up") { ui.more && ui.items.none { it.path == removed } }
        assertEquals(listOf(0, 0), reads.map { it.second })
    }

    @Test fun aRefreshCannotCarryAnUnidentifiedSelectionToASameNamedRow() {
        loadPage()
        val selected = ui.items.first()
        assertTrue(selected.identity.isBlank())
        holdRead { reconcile() }
        model.act(Action.Select(setOf(selected.path)))
        assertEquals(setOf(selected.path), ui.selected)
        release.countDown()
        await("new snapshot") { !ui.loading && ui.more }
        assertTrue(ui.items.any { it.path == selected.path })
        assertTrue(ui.selected.isEmpty())
    }

    @Config(shadows = [ListingDatabase::class, ListingFileIdentity::class])
    @Test fun aStaleSelectAllCannotTreatARefreshingFirstPageAsTheWholeResult() {
        loadPage()
        assertTrue(ui.items.first().identity.isNotBlank())
        val chosen = setOf(ui.items.first().path)
        holdRead { reconcile() }
        model.act(Action.Select(chosen))
        model.act(Action.SelectAll(invert = false))
        await("stale select all") { !ui.selecting }
        assertTrue("selection changed from 1 to ${ui.selected.size} during refresh", ui.selected == chosen)
        assertFalse(firstSignal.isCanceled)
        release.countDown()
        await("current first page") { ui.more && !ui.loading }
        assertEquals(chosen, ui.selected)
        model.act(Action.SelectAll(invert = false))
        await("all pages after refresh") { !ui.selecting && ui.selected.size == 80 }
        assertEquals(ui.items.map { it.path }.toSet(), ui.selected)
        assertEquals(listOf(0, 72), reads.map { it.second })
    }

    @Test fun aPageCannotAppendAtAnOffsetFromAnOlderRevision() {
        loadPage()
        // Isolate the revision under test. Otherwise the first page's delayed
        // filesystem check can discover the deletion in parallel with forget()
        // and schedule a second revision while the test presses More.
        val check = org.robolectric.util.ReflectionHelpers.getField<kotlinx.coroutines.Job>(model, "repair")
        await("initial search page checked") { check.isCompleted }
        assertFalse(check.isCancelled)
        val original = ui.listingGeneration
        ListingDatabase.observe = { signal, offset -> reads.add(signal to offset) }
        val chosen = setOf(ui.items.first().path)
        val removed = ui.items[1].path
        model.act(Action.Select(chosen))
        assertTrue(File(removed).delete())
        runBlocking { app.index.forget(removed) }
        reconcile()
        model.act(Action.More)
        assertFalse("append would skip the new row at position 72", ui.loading)
        assertEquals(chosen, ui.selected)
        assertTrue(reads.isEmpty())
        model.act(Action.Select(emptySet()))
        await("current first page") {
            !ui.loading && ui.more && ui.items.size == 72 && ui.listingGeneration > original &&
                ui.items.none { it.path == removed }
        }
        assertEquals(listOf(0), reads.map { it.second })
        model.act(Action.More)
        await("both pages") { !ui.loading && ui.items.size == 79 }
        assertFalse(ui.more)
        assertEquals(listOf(0, 72), reads.map { it.second })
        val expected = runBlocking { app.index.search("harbor", Sort.NEWEST, 80) }
        assertEquals(expected.map { it.path }, ui.items.map { it.path })
    }

    @Test fun losingAccessBeforeTheReadReturnsRetiresQuietRowsEvenWithoutResuming() {
        loadPage()
        holdRead { reconcile() }
        shadowOf(requireNotNull(app.getSystemService(AppOpsManager::class.java))).setMode(
            "android:manage_external_storage", app.applicationInfo.uid, app.packageName, AppOpsManager.MODE_IGNORED
        )
        assertFalse(Volumes.granted(app))
        release.countDown()
        await("rechecked grant") { !ui.granted }
        assertTrue(ui.items.isEmpty() && ui.selected.isEmpty() && ui.hints.isEmpty() && ui.roots.isEmpty())
        assertEquals(1, reads.size)
    }

    @Test fun oldOffsetsAndInversionAreRejectedBeforeDebounceWithoutDroppingSelection() {
        loadPage()
        val chosen = setOf(ui.items.first().path)
        model.act(Action.Select(chosen))
        ListingDatabase.observe = { signal, offset -> reads.add(signal to offset) }
        reconcile(flush = false)
        model.act(Action.Search("harbor"))
        assertTrue(ui.more && !ui.loading && ui.selected == chosen)
        val messages = mutableListOf<String>()
        val feedback = model.viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            model.events.collect { if (it is Event.Message) messages.add(it.text) }
        }
        model.act(Action.More)
        assertTrue("stale offset accepted", ui.more && !ui.loading)
        model.act(Action.SelectAll(invert = true))
        assertFalse("stale inversion accepted", ui.selecting)
        main.idleFor(180, TimeUnit.MILLISECONDS)
        assertEquals(chosen, ui.selected)
        assertTrue(reads.isEmpty())
        assertTrue("stale actions require feedback", messages.size >= 2)
        feedback.cancel()
        model.act(Action.Select(emptySet()))
        await("revision after selection") { !ui.loading && ui.more && reads.size == 1 }
        model.act(Action.Select(chosen))
        model.act(Action.SelectAll(invert = true))
        await("fresh inversion") { !ui.selecting && ui.selected.size == 79 }
        assertEquals(ui.items.map { it.path }.toSet() - chosen, ui.selected)
        assertEquals(listOf(0, 72), reads.map { it.second })
    }

    @Test fun noGrantCallbackDuringSelectionStillClearsAllRowsAndChoices() {
        loadPage()
        model.act(Action.Select(setOf(ui.items.first().path)))
        app.storageGrants.close() // Model devices that do not provide AppOps callbacks.
        val generation = app.storageGrants.generation.value
        holdFirstRead(Action.SelectAll(invert = false))
        assertTrue(ui.selecting)
        shadowOf(requireNotNull(app.getSystemService(AppOpsManager::class.java))).setMode(
            "android:manage_external_storage", app.applicationInfo.uid, app.packageName, AppOpsManager.MODE_IGNORED
        )
        assertFalse(Volumes.granted(app))
        release.countDown()
        await("direct grant recheck during selection") { !ui.granted }
        assertEquals(generation, app.storageGrants.generation.value)
        assertTrue(!ui.selecting && ui.items.isEmpty() && ui.selected.isEmpty() &&
            ui.hints.isEmpty() && ui.roots.isEmpty())
        assertEquals(listOf(72), reads.map { it.second })
    }

    @Test fun aRevisionInTheMiddleOfSelectAllPreservesTheOriginalChoiceUntilCleared() {
        loadPage()
        val chosen = setOf(ui.items.first().path)
        model.act(Action.Select(chosen))
        holdFirstRead(Action.SelectAll(invert = false))
        reconcile()
        assertTrue(ui.selecting)
        assertFalse(firstSignal.isCanceled)
        release.countDown()
        await("selection invalidated") { !ui.selecting }
        assertTrue(ui.more && ui.items.size == 72)
        assertEquals(chosen, ui.selected)
        assertEquals(listOf(72), reads.map { it.second })
        model.act(Action.Select(emptySet()))
        await("refresh once") { !ui.loading && ui.more && reads.size == 2 }
        assertEquals(listOf(72, 0), reads.map { it.second })
    }

    @Test fun explicitInputReplacesAQuietReadWithoutReinstatingTheOldQuery() {
        loadPage()
        holdRead { reconcile() }
        assertTrue(ui.loading && ui.more && ui.requiresRangeChoice())
        assertEquals(72, ui.items.size)
        model.act(Action.Search("ticket"))
        assertTrue(firstSignal.isCanceled)
        assertTrue(ui.query == "ticket" && ui.loading && ui.items.isEmpty() && ui.hints.isEmpty())
        release.countDown()
        await("replacement query") { !ui.loading && ui.items.singleOrNull()?.name == "ticket.txt" }
        main.idleFor(220, TimeUnit.MILLISECONDS)
        assertEquals("ticket", ui.query)
        assertEquals(listOf(0, 0), reads.map { it.second })
    }

    @Test fun theSelectionHeaderNeverOffersSinglePageSelectAllDuringAnAppend() {
        loadPage()
        val chosen = setOf(ui.items.first().path)
        model.act(Action.Select(chosen))
        holdFirstRead(Action.More)
        assertTrue(ui.loading && ui.more && ui.requiresRangeChoice())
        model.act(Action.SelectAll(invert = true))
        assertEquals(chosen, ui.selected)
        assertFalse(firstSignal.isCanceled)
        release.countDown()
        await("all rows available") { !ui.loading && ui.items.size == 80 }
        assertFalse(ui.requiresRangeChoice())
        assertEquals(chosen, ui.selected)
        assertEquals(listOf(72), reads.map { it.second })
    }

    @Test fun clearingSearchHistoryRetiresAnOlderSuggestionSnapshot() {
        runBlocking { app.index.remember("harbor") }
        model.act(Action.Search(""))
        await("saved suggestion") { !ui.loading && ui.history == listOf("harbor") }
        holdRead { reconcile() }
        assertEquals(listOf(-1), reads.map { it.second })
        model.act(Action.ClearHistory)
        await("clear complete") { ui.history.isEmpty() }
        ListingDatabase.observe = null
        assertTrue(runBlocking { app.index.history() }.isEmpty())
        release.countDown()
        await("old suggestion returned") { !ui.loading }
        assertTrue(ui.history.isEmpty())
    }

    @Test fun aSubmitAfterClearIsRetainedAndAnEarlierSubmitCannotReappear() {
        model.act(Action.Search("harbor"))
        model.act(Action.Submit)
        model.act(Action.Search(""))
        model.act(Action.ClearHistory)
        model.act(Action.Search("ticket"))
        model.act(Action.Submit)
        await("latest term") { !ui.loading && ui.history == listOf("ticket") }
        assertEquals(listOf("ticket"), runBlocking { app.index.history() })
    }

    @Test fun disablingHistoryInAnotherWindowSuppressesPendingSuggestionsAndNewWrites() {
        runBlocking { app.index.remember("harbor") }
        holdRead { model.act(Action.Search("")) }
        assertEquals(listOf(-1), reads.map { it.second })
        app.options.recordSearch = false
        ListingDatabase.observe = null
        release.countDown()
        await("pending suggestion discarded") { !ui.loading }
        assertTrue(ui.history.isEmpty())
        model.act(Action.Search("ticket"))
        model.act(Action.Submit)
        await("search still works") { !ui.loading && ui.items.singleOrNull()?.name == "ticket.txt" }
        assertEquals(listOf("harbor"), runBlocking { app.index.history() })
        model.act(Action.Search(""))
        await("paused history stays private") { !ui.loading }
        assertTrue(ui.history.isEmpty())
    }

    private fun arrivalDuringSelection(page: Page, clear: Action) {
        if (ui.page != page) model.act(Action.Go(page))
        await("first page") { ui.page == page && !ui.loading && ui.more && ui.items.size == 72 }
        model.act(Action.More)
        await("loaded window") { !ui.loading && !ui.more && ui.items.size >= 81 }
        val before = ui.items.map { it.path }.toSet()
        val chosen = setOf(ui.items.first { it.name.startsWith("harbor-") }.path)
        model.act(Action.Select(chosen))
        val arrival = File(ui.path, "arrival.txt").apply { writeText("synthetic") }
        reconcile()
        // Native SQLite is real; the paused Android monotonic clock needs an explicit
        // advance between observations of a write without a CLOSE_WRITE hint.
        main.idleFor(1600, TimeUnit.MILLISECONDS)
        reconcile()
        val indexed = runBlocking { app.index.search("arrival", Sort.NEWEST, 2) }
        assertEquals(listOf(arrival.path), indexed.map { it.path })
        assertEquals(chosen, ui.selected)
        assertEquals(before, ui.items.map { it.path }.toSet())
        model.act(clear)
        // A missed native observer event is repaired by an explicit local read,
        // not by treating an unrelated SQLite revision as directory membership.
        if (page == Page.FILES) model.act(Action.Refresh)
        await("arrival after deselection") {
            !ui.loading && ui.selected.isEmpty() && ui.items.any { it.path == arrival.path }
        }
        assertEquals(page, ui.page)
        assertFalse(ui.more)
        assertEquals(before.size + 1, ui.items.size)
        assertEquals(before + arrival.path, ui.items.map { it.path }.toSet())
    }

    @Test fun homeRecoversAnArrivalAfterBackWithoutLosingItsSecondPage() {
        arrivalDuringSelection(Page.HOME, Action.Back)
    }

    @Test fun directoryRefreshRecoversAnArrivalAfterDeselectWithoutLosingItsSecondPage() {
        arrivalDuringSelection(Page.FILES, Action.Select(emptySet()))
    }

    @Test fun leavingHomeForSearchRetiresTheDeferredHomeRefresh() {
        assertEquals(Page.HOME, ui.page)
        model.act(Action.Select(setOf(ui.items.first().path)))
        reconcile()
        holdFirstRead(Action.Search("ticket"))
        main.idleFor(200, TimeUnit.MILLISECONDS)
        assertFalse(firstSignal.isCanceled)
        release.countDown()
        await("search after selection") { !ui.loading && ui.items.singleOrNull()?.name == "ticket.txt" }
        assertEquals(Page.SEARCH, ui.page)
        assertEquals(listOf(0), reads.map { it.second })
    }

    private fun cycleIndexRoots() {
        val roots = ui.roots.keys.toSet()
        assertTrue(roots.isNotEmpty())
        // Same root paths at both UI boundaries. Exercise the real QueryAccess
        // generation change without an AppOps callback or an intervening main tick.
        runBlocking {
            app.index.setRoots(emptySet())
            assertTrue(firstSignal.isCanceled)
            app.index.setRoots(roots)
        }
        assertTrue(Volumes.granted(app))
        release.countDown()
        await("cancelled snapshot retired") { !ui.loading && !ui.selecting && ui.error != null }
        assertTrue(ui.granted && ui.page == Page.SEARCH && ui.query == "harbor")
        assertEquals(roots, ui.roots.keys)
        assertTrue(ui.items.isEmpty() && ui.hints.isEmpty() && ui.selected.isEmpty() && !ui.more)
    }

    @Test fun aVolumeReturningAtTheSamePathCannotLeaveAnAppendStuckLoading() {
        loadPage()
        model.act(Action.Select(setOf(ui.items.first().path)))
        holdFirstRead(Action.More)
        cycleIndexRoots()
        reconcile()
        await("new first page") { !ui.loading && ui.error == null && ui.more && ui.items.size == 72 }
        model.act(Action.More)
        await("new second page") { !ui.loading && ui.items.size == 80 }
        assertEquals(80, ui.items.distinctBy { it.path }.size)
        assertEquals(listOf(72, 0, 72), reads.map { it.second })
    }

    @Test fun aVolumeReturningDuringSelectAllAllowsAnExplicitRetryOfTheSameQuery() {
        loadPage()
        model.act(Action.Select(setOf(ui.items.first().path)))
        holdFirstRead(Action.SelectAll(invert = false))
        cycleIndexRoots()
        model.act(Action.Search("harbor"))
        await("retry") { !ui.loading && ui.error == null && ui.more && ui.items.size == 72 }
        model.act(Action.SelectAll(invert = false))
        await("all current rows") { !ui.selecting && ui.selected.size == 80 }
        assertEquals(ui.items.map { it.path }.toSet(), ui.selected)
        assertEquals(listOf(72, 0, 72), reads.map { it.second })
    }

    @Test fun userCancellingSelectAllPreservesTheOriginalPageAndSelection() {
        loadPage()
        val original = ui.items
        val chosen = setOf(original.first().path)
        model.act(Action.Select(chosen))
        holdFirstRead(Action.SelectAll(invert = false))
        model.act(Action.CancelSelectionLoad)
        assertTrue(firstSignal.isCanceled)
        release.countDown()
        main.idleFor(200, TimeUnit.MILLISECONDS)
        assertTrue(!ui.selecting && !ui.loading && ui.more && ui.error == null)
        assertEquals(original, ui.items)
        assertEquals(chosen, ui.selected)
        model.act(Action.More)
        await("append after cancellation") { !ui.loading && ui.items.size == 80 }
        assertEquals(chosen, ui.selected)
        assertEquals(listOf(72, 72), reads.map { it.second })
    }

    private fun appendDuringQuietRead(page: Page) {
        if (ui.page != page) model.act(Action.Go(page))
        await("first page") { ui.page == page && !ui.loading && ui.more && ui.items.size == 72 }
        val original = ui.items
        observeNative = page == Page.FILES
        ListingDatabase.observeBrowse = page != Page.FILES
        holdRead {
            if (page == Page.FILES) {
                model.act(Action.Refresh)
                main.idleFor(60, TimeUnit.MILLISECONDS)
            } else reconcile()
        }
        assertTrue(ui.loading && ui.more && ui.requiresRangeChoice())
        model.act(Action.More)
        assertFalse(firstSignal.isCanceled)
        assertSame(original, ui.items)
        assertEquals(listOf(0), reads.map { it.second })
        release.countDown()
        await("refreshed page") { !ui.loading && ui.more && ui.items.size == 72 }
        model.act(Action.More)
        await("append on current offset") { !ui.loading && !ui.more && ui.items.size >= 81 }
        assertEquals(ui.items.size, ui.items.distinctBy { it.path }.size)
        assertEquals(if (page == Page.FILES) listOf(0, 0) else listOf(0, 72), reads.map { it.second })
    }

    @Test fun retainedMoreNeverCancelsAQuietHomeRead() = appendDuringQuietRead(Page.HOME)

    @Test fun unrelatedIndexRevisionCannotReloadOrBlockNativePaging() {
        model.act(Action.Go(Page.FILES))
        await("first native page") { !ui.loading && ui.more && ui.items.size == 72 }
        val original = ui.items
        observeNative = true
        // Any native re-read here would hit the real-list barrier. A SQLite
        // audit changes the global index counter, not the directory membership.
        ListingDatabase.observe = { signal, offset -> reads.add(signal to offset) }
        reconcile()
        main.idleFor(350, TimeUnit.MILLISECONDS)
        assertSame(original, ui.items)
        assertTrue(reads.isEmpty())
        model.act(Action.More)
        await("native prefix after unrelated index revision") { !ui.loading && !ui.more && ui.items.size >= 81 }
        assertEquals(listOf(0), reads.map { it.second })
        model.act(Action.SelectAll(invert = false))
        await("native full selection independent of index revision") { !ui.selecting && ui.selected.size >= 81 }
        assertEquals(ui.items.map { it.path }.toSet(), ui.selected)
        assertEquals(listOf(0, 0), reads.map { it.second })
    }

    @Config(shadows = [ListingDatabase::class, ListingFileIdentity::class])
    @Test fun unrelatedFinishedMutationDoesNotReadOrResetTheActiveDirectory() {
        val sibling = File(ui.path, "other-folder").apply { assertTrue(mkdir()) }
        val visible = File(sibling, "untouched.txt").apply { writeText("original") }
        model.act(Action.Go(Page.FILES))
        await("ready") { !ui.loading && ui.items.any { !it.dir } }
        val removed = ui.items.first { !it.dir }
        assertTrue(removed.identity.isNotBlank())
        model.act(Action.Browse(sibling.path))
        await("sibling") { !ui.loading && ui.items.singleOrNull()?.path == visible.path }
        val before = ui.items
        observeNative = true
        ListingDatabase.observe = { signal, offset -> reads.add(signal to offset) }
        assertTrue(app.tasks.submit(Command.Files(Op.TRASH, listOf(removed))))
        await("recoverable commit delivered") { model.overlay.value.result?.recover?.size == 1 }
        assertFalse(File(removed.path).exists())
        // Wait past both the physical-commit debounce and the SQLite revision debounce.
        repeat(20) {
            main.idleFor(110, TimeUnit.MILLISECONDS)
            if (reads.isNotEmpty()) fail("another folder's receipt forced a native read")
            Thread.sleep(10)
        }
        assertSame(before, ui.items)
        assertEquals("original", visible.readText())
        // A publication without an incremental event must still refresh its own parent.
        assertTrue(app.tasks.submit(Command.Create(sibling, "new.txt", false)))
        await("created sibling visible") { ui.items.any { it.name == "new.txt" } }
        assertTrue(reads.isNotEmpty())
    }

    private fun withAnotherWindow(picking: Boolean, check: (MainModel) -> Unit) {
        val other = MainModel(app)
        try {
            other.configure(picking, false, if (picking) listOf("text/plain") else emptyList())
            await("second window ready") {
                val state = other.state.value
                state.granted && state.roots.isNotEmpty() && !state.loading && state.picking == picking
            }
            check(other)
        } finally {
            val job = other.viewModelScope.coroutineContext.job
            other.viewModelScope.cancel()
            await("second window stopped") { job.isCompleted }
        }
    }

    @Config(shadows = [ListingDatabase::class, ListingFileIdentity::class])
    @Test fun anOpenTrashWindowReceivesTheOriginalCopyOfACrossRootMove() {
        val primary = File(ui.path)
        val card = files.newFolder("synthetic-card").canonicalFile
        ShadowEnvironment.addExternalDir(card.path)
        shadowOf(requireNotNull(app.getSystemService(StorageManager::class.java))).addStorageVolume(
            StorageVolumeBuilder("1111-2222", card, "Synthetic card", Process.myUserHandle(),
                Environment.MEDIA_MOUNTED).setIsPrimary(false).setIsRemovable(true).setFsUuid("1111-2222").build()
        )
        assertEquals(listOf(primary, card), Volumes.list(app).map { it.dir })
        reconcile()
        await("both roots bound") { ui.roots.keys == setOf(primary.path, card.path) && !ui.loading }
        val source = File(primary, "ticket.txt")
        val selected = indexedMatches("ticket", listOf(source))
        model.act(Action.Do(Op.CUT, selected))
        model.act(Action.Browse(card.path))
        await("destination ready") {
            ui.path == card.path && ui.directoryTarget?.path == card.path && !ui.loading && ui.cut && ui.clipboard == 1
        }
        withAnotherWindow(picking = false) { other ->
            other.act(Action.Go(Page.TRASH))
            await("second window has an empty bin before paste") {
                other.state.value.run { page == Page.TRASH && !loading && error == null && items.isEmpty() }
            }
            model.act(Action.Paste(ui))
            await("one completed real move") { app.tasks.rows.value.singleOrNull()?.running == false }
            val result = app.tasks.rows.value.single()
            assertTrue(result.status, result.status.startsWith("移动完成，原卷副本保存在回收站"))
            assertFalse(source.exists())
            assertEquals("synthetic", File(card, source.name).readText())
            val receipts = File(app.filesDir, "recovery")
            val ticket = FileOps(listOf(primary, card), receipts).listTrash().single()
            assertEquals(source, ticket.original)
            assertEquals("synthetic", File(primary, "$TRASH/${ticket.id}/data").readText())
            assertArrayEquals(File(receipts, "${ticket.id}.txt").readBytes(),
                File(primary, "$TRASH/${ticket.id}/origin.txt").readBytes())
            // Do not use Refresh, foreground(), another Go() or a synthetic event to repair a lost notification.
            await("the open bin must receive the original copy without reopening") {
                other.state.value.run {
                    page == Page.TRASH && !loading && error == null &&
                        items.singleOrNull()?.let { it.path == ticket.id && it.evidence == source.path } == true
                }
            }
        }
    }

    @Test fun stoppingThePickerKeepsWatchingTheVisibleWindowsOwnNestedDirectory() {
        val active = File(ui.path, "first/private-view").apply { assertTrue(mkdirs()) }
        val chooser = File(ui.path, "second/picker-view").apply { assertTrue(mkdirs()) }
        // Wait at completed FileObserver registration boundaries. No injected callbacks,
        // index revisions or manual refreshes may stand in for the external CREATE.
        val watch = ReflectionHelpers.getField<Any>(app.sync, "watch")
        fun watching(folder: File) = synchronized(watch) {
            ReflectionHelpers.getField<Map<String, android.os.FileObserver>>(watch, "watchers")
                .containsKey(folder.path)
        }
        withAnotherWindow(picking = true) { picker ->
            model.foreground(true)
            try {
                model.act(Action.Browse(active.path))
                await("first window observing its directory") {
                    ui.path == active.path && !ui.loading && ui.error == null && watching(active)
                }
                picker.foreground(true)
                try {
                    picker.act(Action.Browse(chooser.path))
                    await("picker observing its own directory") {
                        val state = picker.state.value
                        state.path == chooser.path && !state.loading && state.error == null && watching(chooser)
                    }
                } finally {
                    picker.foreground(false)
                }
                await("picker observer detached") { !watching(chooser) }
                assertTrue("stopping the picker dropped the visible window's observer", watching(active))
                val child = File(active, "external-arrival")
                val previous = ui.listingGeneration
                assertTrue(child.mkdir())
                await("FileObserver CREATE delivered to the remaining window") {
                    !ui.loading && ui.listingGeneration != previous && ui.items.singleOrNull()?.path == child.path
                }
                assertEquals(active.path, ui.path)
            } finally {
                model.foreground(false)
            }
            await("last window detached") { !watching(active) }
        }
    }

    @Config(shadows = [ListingDatabase::class, ListingFileIdentity::class])
    @Test fun aGetContentWindowCannotRedirectTheSelectionWhenAnUnrelatedCreateFinishes() {
        val pickerFolder = File(ui.path, "picker").apply { assertTrue(mkdir()) }
        val pickable = File(pickerFolder, "picker.txt").apply { writeText("for the picker") }
        val output = File(ui.path, "output").apply { assertTrue(mkdir()) }
        val published = File(output, "created.txt")
        model.act(Action.Go(Page.FILES))
        await("active directory") { !ui.loading && ui.items.any { !it.dir } }
        val selected = ui.items.first { !it.dir }
        assertTrue(selected.identity.isNotBlank())
        model.act(Action.Select(setOf(selected.path)))
        val before = ui
        assertEquals(setOf(selected.path), before.selected)
        withAnotherWindow(picking = true) { picker ->
            picker.act(Action.Browse(pickerFolder.path))
            await("GET_CONTENT directory") {
                val state = picker.state.value
                !state.loading && state.items.singleOrNull()?.path == pickable.path
            }
            assertNotEquals(before.path, picker.state.value.path)
            assertEquals(before.tabs.size, picker.state.value.tabs.size)
            assertTrue(app.tasks.submit(Command.Create(output, published.name, false)))
            await("unrelated create delivered") { model.overlay.value.result?.location == published }
            assertTrue(published.isFile)
            assertEquals(before.path, ui.path)
            assertEquals(before.tabs, ui.tabs)
            assertEquals(before.tabIds, ui.tabIds)
            assertEquals(before.selected, ui.selected)
            assertEquals(listOf(selected), ui.chosenRows())
            assertEquals(pickerFolder.path, picker.state.value.path)
            assertNull(picker.overlay.value.result)
        }
    }

    @Test fun aCommittedDirectoryRenameRemapsEachWindowsOwnTabsAndDescendants() {
        val root = File(ui.path)
        val source = File(root, "oldfolder").apply { assertTrue(mkdir()) }
        val target = File(root, "newfolder")
        val nested = File(source, "nested").apply { assertTrue(mkdir()) }
        val file = File(nested, "inside.txt").apply { writeText("synthetic") }
        val renamedNested = File(target, nested.name)
        val similar = File(root, "oldfolder-other").apply { assertTrue(mkdir()) }
        val otherFolder = File(root, "elsewhere").apply { assertTrue(mkdir()) }
        reconcile()
        main.idleFor(1600, TimeUnit.MILLISECONDS)
        reconcile()
        val folder = runBlocking { app.index.search("oldfolder", Sort.NAME, 8).single { it.path == source.path } }
        withAnotherWindow(picking = false) { other ->
            fun navigate(window: MainModel, action: Action) {
                window.act(action)
                await("window listing") { !window.state.value.loading }
                assertNull(window.state.value.error)
            }
            navigate(model, Action.Browse(source.path))
            navigate(model, Action.AddTab)
            navigate(model, Action.Browse(similar.path))
            navigate(model, Action.Tab(0))
            navigate(other, Action.Browse(otherFolder.path))
            navigate(other, Action.AddTab)
            navigate(other, Action.Browse(nested.path))
            val first = ui
            val second = other.state.value
            assertEquals(listOf(source.path, similar.path), first.tabs)
            assertEquals(listOf(otherFolder.path, nested.path), second.tabs)
            assertEquals(file.path, second.items.single().path)
            assertTrue(app.tasks.submit(Command.Files(Op.RENAME, listOf(folder), target.name)))
            await("rename delivered to both windows") {
                model.overlay.value.result?.location == target && other.overlay.value.result?.location == target
            }
            assertEquals(listOf(target.path, similar.path), ui.tabs)
            assertEquals(listOf(otherFolder.path, renamedNested.path), other.state.value.tabs)
            assertEquals(first.tabIds, ui.tabIds)
            assertEquals(second.tabIds, other.state.value.tabIds)
            assertEquals(first.tab, ui.tab)
            assertEquals(second.tab, other.state.value.tab)
            await("both new directories listed") { !ui.loading && !other.state.value.loading }
            assertEquals(target.path, ui.path)
            assertEquals(renamedNested.path, ui.items.single().path)
            assertEquals(renamedNested.path, other.state.value.path)
            assertEquals(File(renamedNested, file.name).path, other.state.value.items.single().path)
        }
    }

    @Test fun retainedMoreNeverCancelsAQuietDirectoryRead() = appendDuringQuietRead(Page.FILES)

    @Test fun finishingASizeTaskDoesNotDiscardAnotherSelectionOrCancelAnAppend() {
        loadPage()
        val file = ui.items.first()
        val chosen = setOf(ui.items[1].path)
        model.act(Action.Select(chosen))
        holdFirstRead(Action.More)
        assertTrue(app.tasks.submit(Command.Files(Op.SIZE, listOf(file))))
        await("size result") { model.overlay.value.result != null }
        val result = requireNotNull(model.overlay.value.result)
        assertFalse(result.failed)
        assertEquals(file.size, requireNotNull(result.size))
        assertFalse(firstSignal.isCanceled)
        assertEquals(chosen, ui.selected)
        release.countDown()
        await("unchanged append") { !ui.loading && ui.items.size == 80 }
        assertEquals(chosen, ui.selected)
        assertEquals(listOf(72), reads.map { it.second })
    }

    @Test fun browsingAndChangingTabsNeverPairANewPathWithOldRows() {
        val parent = ui.path
        val child = File(parent, "items").apply { assertTrue(mkdir()) }
        val file = File(child, "inside.txt").apply { writeText("synthetic") }
        model.act(Action.Go(Page.FILES))
        await("root") { !ui.loading && ui.page == Page.FILES && ui.items.isNotEmpty() }
        val frames = mutableListOf<UiState>()
        val observer = model.viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            model.state.collect { frames.add(it) }
        }
        model.act(Action.AddTab)
        await("new tab") { !ui.loading && ui.tab == 1 && ui.items.isNotEmpty() }
        model.act(Action.Browse(child.path))
        await("inside tab") { !ui.loading && ui.items.singleOrNull()?.path == file.path }
        model.act(Action.Tab(0))
        await("original tab") { !ui.loading && ui.path == parent && ui.tab == 0 && ui.items.isNotEmpty() }
        observer.cancel()
        assertTrue(frames.any { it.path == child.path })
        for (frame in frames) {
            assertEquals(frame.path, frame.tabs[frame.tab])
            assertTrue(frame.items.all { File(it.path).parent == frame.path })
        }
    }

    @Test fun closingBackgroundTabsPreservesTheLoadedWindowAndScrollAnchor() {
        val root = ui.path
        val other = File(root, "background").apply { assertTrue(mkdir()) }.path
        fun perform(action: Action) {
            model.act(action)
            await("tab listing") { !ui.loading }
            assertNull(ui.error)
        }
        perform(Action.Go(Page.FILES))
        for (same in listOf(false, true)) for (before in listOf(false, true)) {
            if (before && !same) perform(Action.Browse(other))
            perform(Action.AddTab)
            if (!same) perform(Action.Browse(if (before) root else other))
            if (!before) perform(Action.Tab(0))
            assertEquals(2, ui.tabs.size)
            assertEquals(if (before) 1 else 0, ui.tab)
            assertEquals(root, ui.path)
            perform(Action.More)
            val visible = ui
            assertTrue(visible.items.size > 73 && !visible.more)
            val key = requireNotNull(visible.directoryKey())
            val memory = DirectoryMemory()
            memory.save(key, DirectoryMark(visible.items[73].path, 73, 12))

            model.act(Action.Tab(if (before) 0 else 1, close = true))
            assertEquals(listOf(root), ui.tabs)
            assertEquals(ui.tabs, app.options.tabs)
            assertEquals(0, ui.tab)
            assertEquals(root, ui.path)
            assertFalse(ui.loading || ui.more)
            assertSame(visible.items, ui.items)
            assertEquals(key, ui.directoryKey())
            assertEquals(Landing(73, 12), memory.restore(requireNotNull(ui.directoryKey()), ui.items, null))
        }
    }

    @Config(shadows = [ListingDatabase::class, ListingFileIdentity::class])
    @Test fun closingAnEarlierCopyKeepsTheAppendAndSelectionButClosingTheActiveTabSwitches() {
        model.act(Action.Go(Page.FILES))
        await("first tab") { !ui.loading && ui.more }
        val first = requireNotNull(ui.directoryKey())
        model.act(Action.AddTab)
        await("duplicate tab") { ui.tab == 1 && !ui.loading && ui.more }
        val active = requireNotNull(ui.directoryKey())
        assertNotEquals(first, active)
        observeNative = true
        holdFirstRead(Action.More)
        val chosen = setOf(ui.items.first().path)
        model.act(Action.Select(chosen))
        assertEquals(chosen, ui.selected)
        // A late click dispatched before selection mode hid the tab strip.
        model.act(Action.Tab(0, close = true))
        assertEquals(active, ui.directoryKey())
        assertEquals(chosen, ui.selected)
        assertFalse(firstSignal.isCanceled)
        release.countDown()
        await("same append") { !ui.loading && !ui.more && ui.items.size >= 81 }
        assertEquals(chosen, ui.selected)
        assertEquals(listOf(0), reads.map { it.second })

        model.act(Action.Select(emptySet()))
        model.act(Action.AddTab)
        await("new duplicate") { ui.tab == 1 && !ui.loading }
        assertNotEquals(first, ui.directoryKey())
        assertNotEquals(active, ui.directoryKey())
        model.act(Action.More)
        await("new second page") { !ui.loading && !ui.more }
        val rows = ui.items
        model.act(Action.Tab(1))
        assertSame(rows, ui.items)
        model.act(Action.Tab(1, close = true))
        assertTrue(ui.loading && ui.items.isEmpty())
        await("remaining tab") { !ui.loading && ui.tab == 0 && ui.more }
        assertEquals(active, ui.directoryKey())
    }

    @Test fun aQueuedDirectoryRenameRetiresOldRowsBeforeTheNewPathIsPublished() {
        val source = File(ui.path, "oldfolder").apply { assertTrue(mkdir()) }
        val target = File(ui.path, "newfolder")
        val file = File(source, "inside.txt").apply { writeText("synthetic") }
        val moved = File(target, file.name)
        reconcile()
        main.idleFor(1600, TimeUnit.MILLISECONDS)
        reconcile()
        val folder = runBlocking { app.index.search("oldfolder", Sort.NAME, 8).single { it.path == source.path } }
        model.act(Action.Browse(source.path))
        await("source") { !ui.loading && ui.items.singleOrNull()?.path == file.path }
        val frames = mutableListOf<UiState>()
        val observer = model.viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            model.state.collect { if (it.path == target.path) frames.add(it) }
        }
        assertTrue(app.tasks.submit(Command.Files(Op.RENAME, listOf(folder), target.name)))
        await("moved folder") { !ui.loading && ui.path == target.path && ui.items.singleOrNull()?.path == moved.path }
        observer.cancel()
        assertTrue(frames.isNotEmpty())
        for (frame in frames) {
            assertTrue(frame.items.all { File(it.path).parent == frame.path })
            assertTrue(frame.selected.isEmpty() && frame.hints.isEmpty())
        }
        assertEquals("synthetic", moved.readText())
        assertFalse(source.exists())
    }
}
