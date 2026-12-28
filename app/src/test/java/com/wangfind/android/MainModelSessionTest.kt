package com.wangfind.android

import android.app.AppOpsManager
import android.net.Uri
import android.os.Environment
import android.os.Looper
import android.os.Process
import android.os.storage.StorageManager
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.jobs.Command
import com.wangfind.android.model.Action
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Op
import com.wangfind.android.model.Page
import com.wangfind.android.model.Sort
import com.wangfind.android.model.UiState
import com.wangfind.android.storage.Boundaries
import com.wangfind.android.storage.FileFacts
import com.wangfind.android.storage.Volumes
import com.wangfind.android.ui.directoryAvailable
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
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
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.ShadowEnvironment
import org.robolectric.shadows.StorageVolumeBuilder

/** Drive the production view model, volume observer, SQLite queries and task queue together. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = WangFind::class)
@LooperMode(LooperMode.Mode.PAUSED)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class MainModelSessionTest {
    @get:Rule val files = TemporaryFolder()
    private val app get() = ApplicationProvider.getApplicationContext<WangFind>()
    private val main get() = shadowOf(Looper.getMainLooper())
    private lateinit var volume: File
    private lateinit var model: MainModel
    private val ui get() = model.state.value

    private fun authorize(mode: Int) {
        shadowOf(requireNotNull(app.getSystemService(AppOpsManager::class.java))).setMode(
            "android:manage_external_storage", app.applicationInfo.uid, app.packageName, mode
        )
        assertEquals(mode == AppOpsManager.MODE_ALLOWED, Volumes.granted(app))
    }

    @Before fun prepare() {
        volume = files.newFolder("synthetic").canonicalFile
        ShadowEnvironment.addExternalDir(volume.path)
        val storage = shadowOf(requireNotNull(app.getSystemService(StorageManager::class.java)))
        storage.resetStorageVolumeList()
        storage.addStorageVolume(
            StorageVolumeBuilder("primary", volume, "Synthetic", Process.myUserHandle(),
                Environment.MEDIA_MOUNTED).setIsPrimary(true).build()
        )
        authorize(AppOpsManager.MODE_ALLOWED)
        assertEquals(volume, Volumes.list(app).single().dir)
        runBlocking {
            withTimeout(20_000) {
                app.sync.deferred()
                val batch = app.index.begin(volume.path, full = false)
                val entries = listOf("望测毕业设计甲.pdf", "望测毕业设计乙.pdf", "望测年报.txt").map { name ->
                    val file = File(volume, name).apply { writeText("synthetic $name") }
                    val stat = requireNotNull(Boundaries.stat(file))
                    FileFacts.entry(file, volume.path, false, stat.bytes, stat.modified,
                        stat.identity, System.currentTimeMillis()).copy(hidden = false)
                }
                app.index.upsert(batch, entries)
                app.index.finish(batch, true)
            }
        }
    }

    @After fun stopBeforeRemovingVolume() {
        if (::model.isInitialized) {
            model.foreground(false)
            model.viewModelScope.cancel()
        }
        runBlocking { withTimeout(15_000) { app.processScope.coroutineContext.job.cancelAndJoin() } }
        main.idle()
        app.index.close()
    }

    /** Advance Android timers such as input debounce. SQLite and command I/O use real dispatchers. */
    private fun awaitState(message: String, ready: (UiState) -> Boolean) = runBlocking {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (true) {
            main.idleFor(110, TimeUnit.MILLISECONDS)
            if (ready(ui)) break
            if (System.nanoTime() >= end) {
                fail("$message, granted=${ui.granted}, roots=${ui.roots.size}, rows=${ui.items.size}, " +
                    "loading=${ui.loading}, error=${ui.error != null}")
            }
            delay(10)
        }
    }

    private fun launchPicker(pick: Boolean = false, multiple: Boolean = false) {
        model = MainModel(app)
        model.configure(pick, multiple, if (pick) listOf("application/pdf") else emptyList())
        awaitState("initial volume") { it.granted && it.path == volume.path && !it.loading }
        search("望测", 3)
    }

    private fun search(text: String, count: Int) {
        model.act(Action.Search(text))
        awaitState("search") {
            it.page == Page.SEARCH && it.query == text && !it.loading && it.items.size == count
        }
        assertNull(ui.error)
    }

    @Test fun pauseHidesSuggestionsAndSkipsNewWritesUntilResumedWithoutErasingPreviousTerms() {
        launchPicker()
        model.act(Action.Submit)
        val expected = listOf("望测")
        awaitState("first search recorded") { it.history == expected }
        model.act(Action.Go(Page.SETTINGS))
        model.act(Action.RecordSearch(false))
        assertFalse(app.options.recordSearch)
        assertFalse(ui.recordSearch)
        assertTrue(ui.history.isEmpty())
        search("年报", 1)
        model.act(Action.Submit)
        search("", 0)
        assertTrue(ui.history.isEmpty())
        assertEquals(expected, runBlocking { app.index.history() })

        model.act(Action.Go(Page.SETTINGS))
        model.act(Action.RecordSearch(true))
        search("", 0)
        assertTrue(app.options.recordSearch)
        assertEquals(expected, ui.history)
        model.act(Action.ClearHistory)
        awaitState("confirmed clear") { it.history.isEmpty() }
        assertTrue(runBlocking { app.index.history() }.isEmpty())
    }

    @Test fun favoriteOrderAndHiddenFilterReachSavedPagesWithoutReorderingVisits() {
        fun saved(name: String, text: String) = File(volume, name).apply {
            requireNotNull(parentFile).mkdirs()
            writeText(text)
        }.path
        val first = saved("z.pdf", "short")
        val second = saved("a.txt", "a longer text")
        val hidden = saved(".private/note.txt", "hidden")
        val dot = saved(".local", "dot")
        val favorites = listOf(dot, first, hidden, second)
        val recent = listOf(second, dot, first, hidden)
        app.options.favorites = favorites
        app.options.recent = recent
        launchPicker()
        fun verify(action: Action, expected: List<String>) {
            model.act(action)
            awaitState("saved list") { !it.loading }
            assertNull(ui.error)
            assertEquals(expected, ui.items.map(Entry::path))
        }
        verify(Action.Go(Page.FAVORITES), listOf(first, second))
        verify(Action.Order(Sort.SIZE), listOf(second, first))
        verify(Action.Order(Sort.NAME), listOf(second, first))
        verify(Action.Order(Sort.NEWEST), listOf(first, second))
        verify(Action.ToggleHidden, favorites)
        verify(Action.Go(Page.RECENT), recent)
        verify(Action.ToggleHidden, listOf(second, first))
        assertEquals(favorites, app.options.favorites)
        assertEquals(recent, app.options.recent)
    }

    @Test fun regrantBeforeMainConsumesEmptyRootsRebindsTheSameVolumeAndRetiresClipboard() {
        launchPicker()
        val first = ui.items.first()
        model.act(Action.Do(Op.COPY_PATH, listOf(first)))
        val queued = runBlocking {
            withTimeout(5000) { model.events.filterIsInstance<Event.Path>().first() }
        }
        assertEquals(first.path, queued.value)
        assertTrue(model.mayDeliver(queued))
        model.act(Action.Do(Op.COPY, listOf(first)))
        assertEquals(1, ui.clipboard)

        // Deliberately keep the main looper paused for BOTH changes. StateFlow may coalesce
        // initial -> empty -> initial while the view model has already erased its local state.
        authorize(AppOpsManager.MODE_IGNORED)
        assertFalse(model.mayDeliver(queued))
        model.foreground(true)
        assertFalse(ui.granted)
        assertTrue(ui.items.isEmpty() && ui.roots.isEmpty() && ui.hints.isEmpty())
        assertEquals(0, ui.clipboard)
        runBlocking { withTimeout(10_000) { app.sync.roots.first { it?.isEmpty() == true } } }
        authorize(AppOpsManager.MODE_ALLOWED)
        model.foreground(true)
        runBlocking {
            withTimeout(10_000) {
                app.sync.roots.first { roots -> roots?.singleOrNull()?.dir == volume }
            }
        }
        awaitState("same volume after regrant") { it.granted && it.path == volume.path }
        assertFalse(model.mayDeliver(queued))
        assertEquals(0, ui.clipboard)
        assertTrue(ui.query.isEmpty())
        assertTrue(ui.selected.isEmpty())
    }

    @Test fun backgroundNotificationsRetireConflictAndPathBeforeSameVolumeIsRebound() {
        launchPicker()
        val row = ui.items.first()
        model.act(Action.Do(Op.COPY_PATH, listOf(row)))
        val old = runBlocking { withTimeout(5_000) { model.events.filterIsInstance<Event.Path>().first() } }
        model.act(Action.Do(Op.COPY, listOf(row)))
        assertEquals(1, ui.clipboard)
        val queue = app.tasks
        assertTrue(queue.submit(Command.Create(volume, row.name, false)))
        val previous = runBlocking { withTimeout(15_000) { queue.collision.first { it?.name == row.name } } }
        model.foreground(false)

        // Simulate two callbacks after permission was already restored. No Activity is started.
        // Another package's op must not discard our dialog.
        app.storageGrants.changed("another.application")
        assertTrue(model.mayDeliver(old))
        assertNotNull(queue.collision.value)
        app.storageGrants.changed(app.packageName)
        assertNull(queue.collision.value)
        app.storageGrants.changed(null)
        assertTrue(Volumes.granted(app))
        assertFalse(model.mayDeliver(old))
        assertEquals(0, ui.clipboard)
        assertTrue(ui.items.isEmpty())
        assertFalse(queue.resolve(previous, "stale-confirmation.txt"))
        runBlocking { withTimeout(15_000) { queue.rows.first { rows -> rows.none { it.running } } } }
        assertFalse(File(volume, "stale-confirmation.txt").exists())
        assertEquals("synthetic " + row.name, File(row.path).readText())
        model.foreground(true)
        awaitState("same roots after background callbacks") { it.granted && it.path == volume.path }
        assertFalse(model.mayDeliver(old))
        assertNull(queue.retry.value)
    }

    @Test fun aSecondPaneConfirmationCannotOvertakeAnOffMainGrantNotification() {
        launchPicker()
        val row = ui.items.first()
        model.act(Action.Do(Op.COPY, listOf(row)))
        model.act(Action.Dual)
        awaitState("second pane") {
            it.page == Page.FILES && !it.loading && model.overlay.value.run { dual && !loading && error == null }
        }
        val proposal = requireNotNull(model.proposeAlternatePaste(volume.path, false))
        // Keep the main looper paused. This handoff originates directly in the second pane.
        runBlocking(Dispatchers.IO) { app.storageGrants.changed(app.packageName) }
        model.pasteToAlternate(proposal)
        assertTrue(app.tasks.rows.value.isEmpty())
        assertEquals(0, ui.clipboard)
        assertFalse(model.overlay.value.dual)
        assertNull(model.proposeAlternatePaste(volume.path, false))
        assertEquals("synthetic " + row.name, File(row.path).readText())
    }

    @Test fun oldMoveProposalAfterWorkerThreadGrantChange() {
        launchPicker()
        val selected = ui.items.first { !it.pending && !it.dir }
        val to = File(volume, "destination").apply { check(mkdir()) }
        model.act(Action.Do(Op.CUT, listOf(selected)))
        model.act(Action.Go(Page.FILES))
        awaitState("directory") { it.page == Page.FILES && it.clipboard == 1 && !it.loading }
        model.act(Action.Dual)
        model.navigateOther(to.path)
        awaitState("second pane") {
            model.overlay.value.dual && model.overlay.value.alternate == to.path && !model.overlay.value.loading
        }
        val proposal = requireNotNull(model.proposeAlternatePaste(to.path, true))
        val rows = app.tasks.rows.value.size
        runBlocking(Dispatchers.IO) { app.storageGrants.changed(app.packageName) }
        assertTrue(Volumes.granted(app))
        model.pasteToAlternate(proposal)
        assertEquals(rows, app.tasks.rows.value.size)
        assertEquals(0, ui.clipboard)
        assertEquals("synthetic " + selected.name, File(selected.path).readText())
        assertTrue(to.list()!!.isEmpty())
    }

    @Test fun oldRecoveryAfterWorkerThreadGrantChange() {
        launchPicker()
        val selected = ui.items.first { !it.pending && !it.dir }
        model.act(Action.Do(Op.TRASH, listOf(selected)))
        awaitState("recoverable op") { model.overlay.value.result?.recover?.size == 1 }
        assertFalse(File(selected.path).exists())
        val shown = requireNotNull(model.overlay.value.result)
        val rows = app.tasks.rows.value.size
        runBlocking(Dispatchers.IO) { app.storageGrants.changed(app.packageName) }
        assertTrue(Volumes.granted(app))
        model.showResult(shown)
        assertEquals(rows, app.tasks.rows.value.size)
        assertFalse(File(selected.path).exists())
        assertNull(model.overlay.value.result)
    }

    @Test fun returningPickerCannotImportAfterBackgroundGrantChange() {
        launchPicker()
        model.act(Action.Go(Page.FILES))
        awaitState("directory ready") { it.page == Page.FILES && it.directoryAvailable && !it.loading }
        model.act(Action.Import)
        val request = runBlocking {
            val next = async(start = CoroutineStart.UNDISPATCHED) {
                model.events.filterIsInstance<Event.Import>().first()
            }
            withTimeout(15_000) {
                while (!next.isCompleted) {
                    main.idle()
                    delay(10)
                }
                next.await()
            }
        }
        assertTrue(model.mayDeliver(request))
        model.foreground(false)
        app.storageGrants.changed(app.packageName)
        model.finishImport(listOf(Uri.parse("content://com.wangfind.test.synthetic/received")))
        assertFalse(model.mayDeliver(request))
        assertTrue(app.tasks.rows.value.isEmpty())
        model.foreground(true)
        awaitState("return to fresh roots") { it.granted && it.path == volume.path }
        model.finishImport(listOf(Uri.parse("content://com.wangfind.test.synthetic/received")))
        assertTrue(app.tasks.rows.value.isEmpty())
    }

    @Test fun changingInputImmediatelyRetiresOldRowsAndOnlyTheLastQueryWins() {
        launchPicker()
        val old = ui.items.first { it.name.endsWith(".pdf") }
        model.act(Action.Search("bysj"))
        assertTrue(ui.loading)
        assertTrue(ui.items.isEmpty() && ui.hints.isEmpty())
        model.act(Action.Do(Op.COPY, listOf(old)))
        assertEquals(0, ui.clipboard)
        repeat(12) { model.act(Action.Search(if (it % 2 == 0) "毕业设计" else "bysj")) }
        search("年报", 1)
        assertEquals("望测年报.txt", ui.items.single().name)
        assertFalse(ui.hints.containsKey(old.path))
        model.act(Action.Do(Op.COPY, listOf(old)))
        assertEquals(0, ui.clipboard)
        model.act(Action.Do(Op.COPY, ui.items))
        assertEquals(1, ui.clipboard)
    }

    @Test fun aSingleDocumentRequestRejectsMultipleOrIncompatibleRows() {
        launchPicker(pick = true)
        val pdf = ui.items.filter { it.mime == "application/pdf" }
        assertEquals(2, pdf.size)
        val other = ui.items.single { it.mime == "text/plain" }
        assertTrue(other.pending)
        model.act(Action.Select(setOf(other.path)))
        assertTrue(ui.selected.isEmpty())
        model.act(Action.Select(pdf.map { it.path }.toSet()))
        assertTrue(ui.selected.isEmpty())
        model.act(Action.Select(setOf(pdf.first().path)))
        assertEquals(setOf(pdf.first().path), ui.selected)
        model.act(Action.Do(Op.COPY, pdf))
        assertEquals(0, ui.clipboard)
        model.act(Action.Submit)
        assertTrue(runBlocking { app.index.history() }.isEmpty())
    }

    @Test fun finishingAnotherWindowsSizeTaskCannotReplacePickerSelectionOrOpenItsResult() {
        launchPicker(pick = true, multiple = true)
        val available = ui.items.filter { !it.pending }
        assertEquals(2, available.size)
        val wanted = available.map(Entry::path).toSet()
        model.act(Action.Select(ui.items.map(Entry::path).toSet()))
        assertEquals(wanted, ui.selected)
        val row = available.first()
        val result = runBlocking {
            withTimeout(10_000) {
                val answer = async(start = CoroutineStart.UNDISPATCHED) { app.tasks.results.first() }
                assertTrue(app.tasks.submit(Command.Files(Op.SIZE, listOf(row))))
                answer.await()
            }
        }
        assertFalse(result.failed)
        assertEquals(row.size, requireNotNull(result.size))
        main.idleFor(250, TimeUnit.MILLISECONDS)
        assertEquals(wanted, ui.selected)
        assertNull(model.overlay.value.result)
    }
}
