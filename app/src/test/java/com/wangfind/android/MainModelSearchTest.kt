package com.wangfind.android

import android.app.AppOpsManager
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
import com.wangfind.android.model.Filter
import com.wangfind.android.model.Op
import com.wangfind.android.model.Page
import com.wangfind.android.model.Sort
import com.wangfind.android.model.UiState
import com.wangfind.android.storage.Volumes
import com.wangfind.android.ui.DirectoryMark
import com.wangfind.android.ui.DirectoryMemory
import com.wangfind.android.ui.Landing
import com.wangfind.android.ui.directoryKey
import com.wangfind.android.ui.requiresRangeChoice
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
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
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.ReflectorObject
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadow.api.Shadow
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

        @JvmStatic @Implementation
        fun lstat(path: String): StructStat {
            val file = File(path)
            if (file.parentFile != root || root == null || !Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) {
                return Shadow.directlyOn(Os::class.java, "lstat", ClassParameter.from(String::class.java, path))
            }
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
    private val firstSignal get() = reads.first().first

    @Before fun prepare() {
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
        model = MainModel(app)
        model.configure(false, false, emptyList())
        await("initial volume") { ui.granted && ui.path == volume.path && !ui.loading }
    }

    @After fun dispose() {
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
        assertTrue("real search reached SQLite", started.await(15, TimeUnit.SECONDS))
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

    @Test fun everyEmissionRetiresThePreviousQuery() {
        loadPage()
        switchCriteria(Action.Search("ticket")) { it.query == "ticket" }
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
        val chosen = setOf(ui.items.first().path)
        val removed = ui.items[1].path
        model.act(Action.Select(chosen))
        assertTrue(File(removed).delete())
        runBlocking { app.index.forget(removed) }
        reconcile()
        model.act(Action.More)
        assertFalse("append would skip the new row at position 72", ui.loading)
        assertEquals(chosen, ui.selected)
        model.act(Action.Select(emptySet()))
        await("current first page") { ui.more && ui.items.none { it.path == removed } }
        model.act(Action.More)
        await("both pages") { !ui.loading && ui.items.size == 79 }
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

    @Test fun directoryRecoversAnArrivalAfterDeselectWithoutLosingItsSecondPage() {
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
        ListingDatabase.observeBrowse = true
        holdRead { reconcile() }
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
        assertEquals(listOf(0, 72), reads.map { it.second })
    }

    @Test fun retainedMoreNeverCancelsAQuietHomeRead() = appendDuringQuietRead(Page.HOME)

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

    @Test fun closingAnEarlierCopyKeepsTheAppendAndSelectionButClosingTheActiveTabSwitches() {
        model.act(Action.Go(Page.FILES))
        await("first tab") { !ui.loading && ui.more }
        val first = requireNotNull(ui.directoryKey())
        model.act(Action.AddTab)
        await("duplicate tab") { ui.tab == 1 && !ui.loading && ui.more }
        val active = requireNotNull(ui.directoryKey())
        assertNotEquals(first, active)
        ListingDatabase.observeBrowse = true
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
        assertEquals(listOf(72), reads.map { it.second })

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
