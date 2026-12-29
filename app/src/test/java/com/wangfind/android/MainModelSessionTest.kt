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
import com.wangfind.android.jobs.MutationScope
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
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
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
        ListingFileIdentity.root = volume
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
        ListingFileIdentity.root = null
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

    @Test fun aLateProgressStopCannotCancelTheNextIdenticalJob() {
        launchPicker()
        val queue = app.tasks
        val existing = File(ui.items.first().path)
        val initial = existing.readText()
        val command = Command.Create(volume, existing.name, false)
        assertTrue(queue.submit(command))
        awaitState("first conflict") { it.job != null && queue.collision.value != null }
        val first = requireNotNull(queue.collision.value)
        val firstId = queue.rows.value.single().id
        val stop = Action.CancelJob(requireNotNull(ui.job).ticketId)
        assertEquals(firstId, stop.ticketId)
        model.act(stop)
        awaitState("first job stopped") { it.job == null && queue.rows.value.none { row -> row.running } }
        assertTrue(queue.submit(command))
        awaitState("second conflict") { it.job != null && queue.collision.value != null }
        val second = requireNotNull(queue.collision.value)
        assertNotSame(first, second)
        assertNotEquals(firstId, queue.rows.value.single { it.running }.id)
        assertEquals(queue.rows.value.single { it.running }.id, requireNotNull(ui.job).ticketId)
        // The second tap was generated while the first progress row was visible.
        model.act(stop)
        val name = "second-request.txt"
        assertTrue("the second conflict must still accept its own decision", queue.resolve(second, name))
        awaitState("second job complete") { it.job == null && queue.rows.value.none { row -> row.running } }
        assertTrue("a late stop must not cancel the next ticket", File(volume, name).isFile)
        assertEquals(initial, existing.readText())
    }

    @Test fun aStaleRetryCannotConsumeALaterFailedCopy() {
        launchPicker()
        val queue = app.tasks
        val target = File(volume, "copy-target").apply { assertTrue(mkdir()) }
        val attempts = ui.items.take(2)
        fun failCopy(row: Entry, expected: Int) {
            val selection = Command.Files(Op.COPY, listOf(row), destination = target)
            val request = selection.copy(destinationScope = MutationScope.capture(selection, Volumes.list(app)))
            val source = File(row.path)
            val away = Files.move(source.toPath(), File(volume, "away-$expected").toPath())
            assertTrue(queue.submit(request))
            awaitState("failed copy $expected") {
                it.retryTicketId != null && it.retryTicketId == queue.retry.value?.id &&
                    queue.rows.value.size == expected && queue.rows.value.none { ticket -> ticket.running }
            }
            Files.move(away, source.toPath())
            assertEquals(listOf(row), requireNotNull(queue.retry.value).command.entries)
            assertEquals(queue.rows.value.first().id, requireNotNull(ui.retryTicketId))
        }
        failCopy(attempts.first(), 1)
        val stale = Action.Retry(requireNotNull(ui.retryTicketId))
        failCopy(attempts.last(), 2)
        val current = requireNotNull(queue.retry.value)
        val retry = Action.Retry(requireNotNull(ui.retryTicketId))
        assertNotEquals(stale.ticketId, retry.ticketId)
        model.act(stale)
        assertSame("a stale tap must not submit the second copy", current, queue.retry.value)
        assertEquals(2, queue.rows.value.size)
        model.act(retry)
        model.act(retry)
        awaitState("second retry only once") {
            queue.rows.value.size == 3 && queue.rows.value.none { ticket -> ticket.running } &&
                it.retryTicketId == null
        }
        assertEquals(queue.rows.value.map { it.status }.toString(),
            listOf(attempts.last().name), target.list()!!.toList())
        assertArrayEquals(File(attempts.last().path).readBytes(), File(target, attempts.last().name).readBytes())
    }

    /** Wait for an actual one-level pass and its committed row, without advancing the stability clock. */
    private fun observeRetrySource(path: String, pending: Boolean?) = runBlocking {
        val before = app.sync.lastLocalScan.value?.sequence ?: 0L
        app.sync.refreshDirectories(setOf(volume))
        withTimeout(10_000) {
            app.sync.lastLocalScan.first { scan ->
                scan != null && scan.sequence > before && scan.directories == 1 &&
                    app.index.get(path)?.pending == pending
            }
        }
        assertTrue(app.index.isReady(volume.path))
        assertEquals(pending, app.index.get(path)?.pending)
    }

    /** Same temporary absence as aStaleRetry..., but make both filesystem observations deterministic. */
    private fun retryBeforeSourceSettles(): Pair<File, File> {
        launchPicker()
        val queue = app.tasks
        val target = File(volume, "copy-target").apply { assertTrue(mkdir()) }
        val row = ui.items.first { it.mime == "application/pdf" }
        val source = File(row.path)
        val original = source.readBytes()
        val key = requireNotNull(Files.readAttributes(source.toPath(), BasicFileAttributes::class.java).fileKey())
        val selection = Command.Files(Op.COPY, listOf(row), destination = target)
        val request = selection.copy(destinationScope = MutationScope.capture(selection, Volumes.list(app)))
        val away = Files.move(source.toPath(), File(volume, "away").toPath())
        assertTrue(queue.submit(request))
        awaitState("copy failed while source was away") {
            it.retryTicketId != null && it.retryTicketId == queue.retry.value?.id &&
                queue.rows.value.singleOrNull()?.running == false
        }
        val retry = Action.Retry(requireNotNull(ui.retryTicketId))
        observeRetrySource(row.path, pending = null)
        Files.move(away, source.toPath())
        assertEquals(key, Files.readAttributes(source.toPath(), BasicFileAttributes::class.java).fileKey())
        observeRetrySource(row.path, pending = true)
        model.act(retry)
        awaitState("retry stopped while source was settling") {
            queue.rows.value.size == 2 && queue.rows.value.none { ticket -> ticket.running } &&
                it.retryTicketId == null
        }
        assertEquals("文件仍在写入或尚未就绪，请完成后再试", queue.rows.value.first().status)
        assertNull(queue.retry.value)
        assertTrue(target.list()!!.isEmpty())
        assertArrayEquals(original, source.readBytes())
        return source to target
    }

    @Test fun retryOfAReturnedSourceStillUnderObservationRefusesToPublish() {
        retryBeforeSourceSettles()
    }

    @Test fun reselectingASettledSourceCanCopyItAfterTheEarlierRetryWasRefused() {
        val (source, target) = retryBeforeSourceSettles()
        main.idleFor(1600, TimeUnit.MILLISECONDS)
        observeRetrySource(source.path, pending = false)
        search("毕业设计", 2)
        val ready = ui.items.single { it.path == source.path }
        assertFalse(ready.pending)
        model.act(Action.Do(Op.COPY, listOf(ready)))
        assertEquals(1, ui.clipboard)
        model.act(Action.Browse(target.path))
        awaitState("copy destination") { it.path == target.path && it.directoryAvailable && !it.loading }
        model.act(Action.Paste(ui))
        awaitState("fresh copy complete") {
            app.tasks.rows.value.size == 3 && app.tasks.rows.value.none { ticket -> ticket.running }
        }
        assertEquals(listOf(source.name), target.list()!!.toList())
        assertArrayEquals(source.readBytes(), File(target, source.name).readBytes())
        assertNull(app.tasks.retry.value)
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

    @Config(shadows = [ListingFileIdentity::class])
    @Test fun togglingFavoritesOnlyChangesBookmarksAndPersistsAcrossPages() {
        launchPicker()
        val rows = ui.items.take(2)
        assertEquals(2, rows.size)
        val original = rows.associate { it.path to File(it.path).readText() }
        model.act(Action.Do(Op.FAVORITE, rows.map { it.copy() }))
        assertEquals(rows.map { it.path }, ui.favorites)
        assertEquals(ui.favorites, app.options.favorites)
        model.act(Action.Go(Page.FAVORITES))
        awaitState("bookmarks loaded") { it.page == Page.FAVORITES && !it.loading }
        assertNull(ui.error)
        assertEquals(rows.map { it.path }, ui.items.map { it.path })
        val first = ui.items.first()
        model.act(Action.Do(Op.FAVORITE, listOf(first.copy())))
        awaitState("first bookmark removed") { !it.loading && it.items.size == 1 }
        assertEquals(rows.last().path, ui.items.single().path)
        assertEquals(listOf(rows.last().path), app.options.favorites)
        model.act(Action.Do(Op.FAVORITE, ui.items))
        awaitState("last bookmark removed") { !it.loading && it.items.isEmpty() }
        assertNull(ui.error)
        assertTrue(ui.favorites.isEmpty() && app.options.favorites.isEmpty())
        search("望测", 3)
        assertTrue(ui.favorites.isEmpty())
        original.forEach { (path, content) -> assertEquals(content, File(path).readText()) }
        assertTrue(app.tasks.rows.value.isEmpty())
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

    private fun visitDestination(name: String): File {
        val destination = File(volume, name).apply { assertTrue(mkdir()) }
        model.act(Action.Browse(destination.path))
        awaitState("paste destination") { it.path == destination.path && it.directoryAvailable && !it.loading }
        return destination
    }

    /** Keep both objects alive. A matching path, empty listing and mtime cannot identify this directory. */
    private fun replaceDisplayedFolder(folder: File): File {
        fun facts() = Files.readAttributes(folder.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        val original = facts()
        val detached = Files.move(folder.toPath(), File(volume, "detached").toPath()).toFile()
        assertTrue(folder.mkdir())
        Files.setLastModifiedTime(folder.toPath(), original.lastModifiedTime())
        val fresh = facts()
        assertEquals(original.lastModifiedTime(), fresh.lastModifiedTime())
        assertNotEquals(requireNotNull(original.fileKey()), requireNotNull(fresh.fileKey()))
        return detached
    }

    private fun pasteToDisplayedFolder(alternate: Boolean, replace: Boolean, op: Op = Op.CUT) {
        launchPicker()
        val source = ui.items.first()
        assertTrue(source.identity.isNotBlank())
        model.act(Action.Do(op, listOf(source)))
        val folder = if (alternate) {
            val other = File(volume, "chosen").apply { assertTrue(mkdir()) }
            model.act(Action.Dual)
            model.navigateOther(other.path)
            awaitState("alternate destination") {
                model.overlay.value.run { dual && !loading && error == null && this.alternate == other.path }
            }
            other
        } else visitDestination("chosen")
        val origin = ui
        val request = if (alternate) Action.Paste(origin, folder.path, model.overlay.value.directoryTarget)
            else Action.Paste(origin)
        assertEquals(folder.path, requireNotNull(request.target).path)
        val proposal = if (alternate) requireNotNull(model.proposeAlternatePaste(request)) else null
        assertEquals(1, request.count)
        assertEquals(op == Op.CUT, request.cut)
        // Do not idle the main looper between replacement and the user's delayed confirmation.
        val detached = if (replace) replaceDisplayedFolder(folder) else {
            val child = File(folder, "other.txt").apply { writeText("untouched") }
            if (alternate) model.loadOther() else model.act(Action.Refresh)
            awaitState("unrelated child visible") { state ->
                if (alternate) model.overlay.value.run { !loading && neighbors.any { it.path == child.path } }
                else !state.loading && state.items.any { it.path == child.path }
            }
            null
        }
        if (proposal == null) model.actFrom(origin.accessSession, request, origin)
        else model.pasteToAlternate(proposal)
        awaitState("paste settled") { app.tasks.rows.value.none { it.running } }
        if (detached != null) {
            assertTrue("the replacement received a file", folder.list()!!.isEmpty())
            assertTrue(detached.list()!!.isEmpty())
            assertEquals("synthetic " + source.name, File(source.path).readText())
            assertNull(app.tasks.retry.value)
        } else {
            assertEquals(1, app.tasks.rows.value.size)
            assertEquals("untouched", File(folder, "other.txt").readText())
            assertEquals("synthetic " + source.name, File(folder, source.name).readText())
            assertEquals(op == Op.COPY, File(source.path).exists())
        }
    }

    @Config(shadows = [ListingFileIdentity::class])
    @Test fun displayedDestinationRejectsARecreatedFolderBeforeMoveConfirmation() =
        pasteToDisplayedFolder(alternate = false, replace = true)

    @Config(shadows = [ListingFileIdentity::class])
    @Test fun displayedDestinationRejectsARecreatedFolderBeforeDirectCopy() =
        pasteToDisplayedFolder(alternate = false, replace = true, op = Op.COPY)

    @Config(shadows = [ListingFileIdentity::class])
    @Test fun displayedDestinationRejectsARecreatedFolderBeforeAlternateConfirmation() =
        pasteToDisplayedFolder(alternate = true, replace = true)

    @Config(shadows = [ListingFileIdentity::class])
    @Test fun displayedDestinationKeepsPrimaryConfirmationAcrossUnrelatedChildArrival() =
        pasteToDisplayedFolder(alternate = false, replace = false)

    @Config(shadows = [ListingFileIdentity::class])
    @Test fun displayedDestinationKeepsAlternateConfirmationAcrossUnrelatedChildArrival() =
        pasteToDisplayedFolder(alternate = true, replace = false)

    @Test fun displayedDestinationCreateCannotFollowNavigationToAnotherFolder() {
        launchPicker()
        val first = visitDestination("first")
        val origin = ui
        val create = Action.Create("late.txt", false, requireNotNull(origin.directoryTarget))
        val second = visitDestination("second")
        model.actFrom(origin.accessSession, create, origin)
        awaitState("late create settled") { app.tasks.rows.value.none { it.running } }
        assertTrue("a late create followed navigation", second.list()!!.isEmpty())
        assertTrue(first.list()!!.isEmpty())
        model.actFrom(ui.accessSession, Action.Create("current.txt", false, ui.directoryTarget), ui)
        awaitState("current create settled") { app.tasks.rows.value.singleOrNull()?.running == false }
        assertTrue(File(second, "current.txt").isFile)
    }

    @Test fun displayedDestinationCreateCannotWriteIntoARecreatedFolder() {
        launchPicker()
        val folder = visitDestination("chosen")
        val origin = ui
        val create = Action.Create("late", true, requireNotNull(origin.directoryTarget))
        val detached = replaceDisplayedFolder(folder)
        model.actFrom(origin.accessSession, create, origin)
        awaitState("create settled") { app.tasks.rows.value.none { it.running } }
        assertTrue("the new folder was created in the replacement", folder.list()!!.isEmpty())
        assertTrue(detached.list()!!.isEmpty())
        assertNull(app.tasks.retry.value)
    }

    @Test fun displayedDestinationActionsWithoutProofCannotBorrowTheCurrentFolder() {
        launchPicker()
        val source = ui.items.first()
        model.act(Action.Do(Op.COPY, listOf(source)))
        val folder = visitDestination("chosen")
        assertEquals(folder.path, requireNotNull(ui.directoryTarget).path)
        val unbound = ui.copy(directoryTarget = null)
        model.actFrom(unbound.accessSession, Action.Create("old.txt", false, null), unbound)
        model.actFrom(unbound.accessSession, Action.Paste(unbound), unbound)
        assertTrue(app.tasks.rows.value.isEmpty())
        assertEquals(1, ui.clipboard)
        model.act(Action.Dual)
        model.navigateOther(folder.path)
        awaitState("alternate folder has proof") {
            model.overlay.value.run { dual && !loading && directoryTarget?.path == folder.path }
        }
        assertNull(model.proposeAlternatePaste(Action.Paste(ui, folder.path, null)))
        assertNotNull(model.proposeAlternatePaste(Action.Paste(ui, folder.path, model.overlay.value.directoryTarget)))
        assertTrue(app.tasks.rows.value.isEmpty())
        assertTrue(folder.list()!!.isEmpty())
        assertEquals("synthetic " + source.name, File(source.path).readText())
    }

    @Config(shadows = [ListingFileIdentity::class])
    @Test fun displayedDestinationAfterReloadRequiresAFreshTapForTheNewFolderAtTheSamePath() {
        launchPicker()
        val source = ui.items.first()
        model.act(Action.Do(Op.CUT, listOf(source)))
        val folder = visitDestination("chosen")
        val before = ui
        val old = Action.Paste(before)
        val detached = replaceDisplayedFolder(folder)
        model.act(Action.Refresh)
        awaitState("replacement published") {
            it.directoryAvailable && !it.loading && it.directoryTarget?.path == folder.path &&
                it.directoryTarget != before.directoryTarget
        }
        model.actFrom(before.accessSession, old, before)
        model.actFrom(before.accessSession, Action.Create("old.txt", false, before.directoryTarget), before)
        assertTrue(app.tasks.rows.value.isEmpty())
        assertEquals(old.clipboardRevision, ui.clipboardRevision)
        assertEquals("synthetic " + source.name, File(source.path).readText())
        model.act(Action.Paste(ui))
        awaitState("fresh confirmation for replacement") { app.tasks.rows.value.singleOrNull()?.running == false }
        assertEquals("synthetic " + source.name, File(folder, source.name).readText())
        assertEquals(listOf(source.name), folder.list()!!.toList())
        assertFalse(File(source.path).exists())
        assertTrue(detached.list()!!.isEmpty())
    }

    private fun replaceBeforePaste(firstOp: Op, secondOp: Op) {
        launchPicker()
        val first = ui.items.first()
        val second = ui.items.last()
        assertTrue(first.identity.isNotBlank() && second.identity.isNotBlank())
        model.act(Action.Do(firstOp, listOf(first)))
        val destination = visitDestination("destination")
        assertEquals(1, ui.clipboard)
        assertEquals(firstOp == Op.CUT, ui.cut)
        val stale = Action.Paste(ui)

        model.act(Action.Do(secondOp, listOf(second)))
        assertEquals(secondOp == Op.CUT, ui.cut)
        assertNotEquals(stale.clipboardRevision, ui.clipboardRevision)
        model.act(stale)
        assertTrue("the original tap must not start a job for the replacement", app.tasks.rows.value.isEmpty())
        assertEquals(1, ui.clipboard)
        assertTrue(destination.list()!!.isEmpty())
        assertEquals("synthetic " + second.name, File(second.path).readText())

        val current = Action.Paste(ui)
        model.act(current)
        model.act(current)
        awaitState("fresh paste exactly once") {
            it.clipboard == 0 && app.tasks.rows.value.singleOrNull()?.running == false
        }
        assertEquals(listOf(second.name), destination.list()!!.toList())
        assertEquals("synthetic " + second.name, File(destination, second.name).readText())
        assertEquals("synthetic " + first.name, File(first.path).readText())
        assertEquals(secondOp == Op.COPY, File(second.path).exists())
    }

    @Config(shadows = [ListingFileIdentity::class])
    @Test fun latePrimaryCopyCannotMoveWithoutConfirmation() = replaceBeforePaste(Op.COPY, Op.CUT)

    @Config(shadows = [ListingFileIdentity::class])
    @Test fun latePrimaryMoveCannotConfirmAnotherCutOfTheSameSize() = replaceBeforePaste(Op.CUT, Op.CUT)

    @Config(shadows = [ListingFileIdentity::class])
    @Test fun latePrimaryCopyCannotConsumeAnotherCopyOfTheSameSize() = replaceBeforePaste(Op.COPY, Op.COPY)

    @Config(shadows = [ListingFileIdentity::class])
    @Test fun latePrimaryPasteCannotFollowNavigationToADifferentDestination() {
        launchPicker()
        val source = ui.items.first()
        model.act(Action.Do(Op.CUT, listOf(source)))
        val first = visitDestination("first")
        val stale = Action.Paste(ui)
        val second = visitDestination("second")
        model.act(stale)
        assertTrue("the confirmed folder has changed", app.tasks.rows.value.isEmpty())
        assertEquals(1, ui.clipboard)
        assertTrue(first.list()!!.isEmpty() && second.list()!!.isEmpty())
        assertEquals("synthetic " + source.name, File(source.path).readText())
    }

    @Config(shadows = [ListingFileIdentity::class])
    @Test fun latePrimaryCancelCannotClearANewCutEvenOfTheSameFile() {
        launchPicker()
        val cut = Action.Do(Op.CUT, listOf(ui.items.first()))
        model.act(cut)
        val stale = Action.ClearClipboard(ui.clipboardRevision)
        model.act(stale)
        assertEquals(0, ui.clipboard)
        model.act(cut)
        assertEquals(1, ui.clipboard)
        model.act(stale)
        assertEquals("the new request must survive the second tap", 1, ui.clipboard)
        model.act(Action.ClearClipboard(ui.clipboardRevision))
        assertEquals(0, ui.clipboard)
        assertTrue(app.tasks.rows.value.isEmpty())
    }

    /** Keep the displayed object alive and preserve every visible fact except its file key. */
    private fun replaceDisplayedSource(row: Entry): File {
        val source = File(row.path)
        fun facts() = Files.readAttributes(source.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        val before = facts()
        val detached = Files.move(source.toPath(), File(volume, "detached-original").toPath()).toFile()
        source.writeText("#".repeat(before.size().toInt()))
        Files.setLastModifiedTime(source.toPath(), before.lastModifiedTime())
        val after = facts()
        assertEquals(before.size(), after.size())
        assertEquals(before.lastModifiedTime(), after.lastModifiedTime())
        assertNotEquals(requireNotNull(before.fileKey()), requireNotNull(after.fileKey()))
        assertNotEquals(detached.readText(), source.readText())
        assertSame(row, ui.items.single { it.path == row.path })
        return detached
    }

    @Test fun displayedSourceCannotBeReplacedBeforeCopyIsTapped() {
        launchPicker()
        val origin = ui
        val source = origin.items.first()
        val detached = replaceDisplayedSource(source)
        // No idle, refresh or navigation until the user taps copy on the already visible row.
        model.actFrom(origin.accessSession, Action.Do(Op.COPY, listOf(source)), origin)
        val destination = visitDestination("copy")
        model.actFrom(ui.accessSession, Action.Paste(ui), ui)
        awaitState("copy settled") { app.tasks.rows.value.none { it.running } }
        assertEquals("synthetic " + source.name, detached.readText())
        val replacement = File(source.path).readText()
        assertNotEquals(detached.readText(), replacement)
        assertFalse("a replacement was copied from the old row",
            destination.listFiles()!!.any { it.isFile && it.readText() == replacement })
    }

    @Test fun displayedSourceCannotBeReplacedBeforeMultiFileZipIsConfirmed() {
        launchPicker()
        val origin = ui
        val selected = origin.items.take(2)
        val source = selected.last()
        val archive = File(volume, "bundle.zip")
        val detached = replaceDisplayedSource(source)
        model.actFrom(origin.accessSession, Action.Do(Op.ZIP, selected, archive.name), origin)
        awaitState("zip settled") { app.tasks.rows.value.none { it.running } }
        assertEquals("synthetic " + source.name, detached.readText())
        assertEquals("synthetic " + selected.first().name, File(selected.first().path).readText())
        val replacement = File(source.path).readBytes()
        assertFalse(detached.readBytes().contentEquals(replacement))
        if (archive.isFile) ZipFile(archive).use { zip ->
            for (entry in zip.entries().asSequence().filterNot { it.isDirectory }) {
                val bytes = zip.getInputStream(entry).use { it.readBytes() }
                assertFalse("a replacement was archived from the old row", bytes.contentEquals(replacement))
            }
        }
    }

    @Test fun primaryCopyKeepsItsDeferredProofAfterSubmitAndRejectsTheWrongMode() {
        launchPicker()
        val source = ui.items.first()
        assertTrue(source.identity.isBlank())
        model.act(Action.Do(Op.COPY, listOf(source)))
        val destination = visitDestination("copy")
        val request = Action.Paste(ui)
        model.act(request.copy(cut = true))
        assertTrue(app.tasks.rows.value.isEmpty())
        assertEquals(request.clipboardRevision, ui.clipboardRevision)
        model.act(request)
        awaitState("copy with deferred binding") {
            it.clipboard == 0 && app.tasks.rows.value.singleOrNull()?.running == false
        }
        assertEquals("synthetic " + source.name, File(source.path).readText())
        assertEquals("synthetic " + source.name, File(destination, source.name).readText())
    }

    @Config(shadows = [ListingFileIdentity::class])
    @Test fun lateAlternateCopyCannotPrepareAProposalForAnotherCopyOfTheSameSize() {
        launchPicker()
        val first = ui.items.first()
        val second = ui.items.last()
        model.act(Action.Do(Op.COPY, listOf(first)))
        model.act(Action.Dual)
        awaitState("second pane") {
            it.page == Page.FILES && model.overlay.value.run { dual && !loading && error == null }
        }
        val path = model.overlay.value.alternate
        val oldButton = Action.Paste(ui, path, model.overlay.value.directoryTarget)
        val oldProposal = requireNotNull(model.proposeAlternatePaste(oldButton))
        model.act(Action.Do(Op.COPY, listOf(second)))
        model.pasteToAlternate(oldProposal)
        assertTrue(app.tasks.rows.value.isEmpty())
        assertNull("a stale button must not propose the new file", model.proposeAlternatePaste(oldButton))
        val current = Action.Paste(ui, path, model.overlay.value.directoryTarget)
        assertEquals(listOf(second), requireNotNull(model.proposeAlternatePaste(current)).entries)
    }

    @Test fun aSecondPaneConfirmationCannotOvertakeAnOffMainGrantNotification() {
        launchPicker()
        val row = ui.items.first()
        model.act(Action.Do(Op.COPY, listOf(row)))
        model.act(Action.Dual)
        awaitState("second pane") {
            it.page == Page.FILES && !it.loading && model.overlay.value.run { dual && !loading && error == null }
        }
        val request = Action.Paste(ui, volume.path, model.overlay.value.directoryTarget)
        assertFalse(request.cut)
        val proposal = requireNotNull(model.proposeAlternatePaste(request))
        // Keep the main looper paused. This handoff originates directly in the second pane.
        runBlocking(Dispatchers.IO) { app.storageGrants.changed(app.packageName) }
        model.pasteToAlternate(proposal)
        assertTrue(app.tasks.rows.value.isEmpty())
        assertEquals(0, ui.clipboard)
        assertFalse(model.overlay.value.dual)
        assertNull(model.proposeAlternatePaste(request))
        assertEquals("synthetic " + row.name, File(row.path).readText())
    }

    @Config(shadows = [ListingFileIdentity::class])
    @Test fun oldMoveProposalAfterWorkerThreadGrantChange() {
        launchPicker()
        val selected = ui.items.first { !it.pending && !it.dir }
        assertTrue(selected.identity.isNotBlank())
        val to = File(volume, "destination").apply { check(mkdir()) }
        model.act(Action.Do(Op.CUT, listOf(selected)))
        model.act(Action.Go(Page.FILES))
        awaitState("directory") { it.page == Page.FILES && it.clipboard == 1 && !it.loading }
        model.act(Action.Dual)
        model.navigateOther(to.path)
        awaitState("second pane") {
            model.overlay.value.dual && model.overlay.value.alternate == to.path && !model.overlay.value.loading
        }
        val request = Action.Paste(ui, to.path, model.overlay.value.directoryTarget)
        assertTrue(request.cut)
        val proposal = requireNotNull(model.proposeAlternatePaste(request))
        val rows = app.tasks.rows.value.size
        runBlocking(Dispatchers.IO) { app.storageGrants.changed(app.packageName) }
        assertTrue(Volumes.granted(app))
        model.pasteToAlternate(proposal)
        assertEquals(rows, app.tasks.rows.value.size)
        assertEquals(0, ui.clipboard)
        assertEquals("synthetic " + selected.name, File(selected.path).readText())
        assertTrue(to.list()!!.isEmpty())
    }

    @Config(shadows = [ListingFileIdentity::class])
    @Test fun oldRecoveryAfterWorkerThreadGrantChange() {
        launchPicker()
        val selected = ui.items.first { !it.pending && !it.dir }
        assertTrue(selected.identity.isNotBlank())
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

    private fun importFeedback(): Event = runBlocking {
        val next = async(start = CoroutineStart.UNDISPATCHED) {
            model.events.first { it is Event.Import || it is Event.Message && "导入" in it.text }
        }
        withTimeout(15_000) {
            while (!next.isCompleted) {
                main.idle()
                delay(10)
            }
            next.await()
        }
    }

    @Test fun displayedImportCannotFollowNavigationToAnotherFolderBeforeOpeningThePicker() {
        launchPicker()
        val first = visitDestination("first")
        val origin = ui
        val request = Action.Import(requireNotNull(origin.directoryTarget))
        val second = visitDestination("second")
        model.actFrom(origin.accessSession, request, origin)
        assertTrue("the stale request opened the picker for a different path", importFeedback() is Event.Message)
        model.actFrom(ui.accessSession, Action.Import(ui.directoryTarget), ui)
        val fresh = importFeedback()
        assertTrue(fresh is Event.Import && model.mayDeliver(fresh))
        model.finishImport(emptyList())
        assertTrue(first.list()!!.isEmpty() && second.list()!!.isEmpty())
        assertTrue(app.tasks.rows.value.isEmpty())
    }

    @Test fun displayedImportCannotAdoptARecreatedFolderBeforeOpeningThePicker() {
        launchPicker()
        val folder = visitDestination("chosen")
        val origin = ui
        val request = Action.Import(requireNotNull(origin.directoryTarget))
        val detached = replaceDisplayedFolder(folder)
        model.actFrom(origin.accessSession, request, origin)
        assertTrue("the picker was opened for a replacement folder", importFeedback() is Event.Message)
        assertTrue(folder.list()!!.isEmpty() && detached.list()!!.isEmpty())
        assertTrue(app.tasks.rows.value.isEmpty())
    }

    @Test fun displayedImportStillOpensThePickerAfterAnUnrelatedChildArrives() {
        launchPicker()
        val folder = visitDestination("chosen")
        val origin = ui
        val request = Action.Import(requireNotNull(origin.directoryTarget))
        val child = File(folder, "other.txt").apply { writeText("untouched") }
        model.act(Action.Refresh)
        awaitState("unrelated child visible") { state ->
            !state.loading && state.items.any { it.path == child.path }
        }
        model.actFrom(origin.accessSession, request, origin)
        val feedback = importFeedback()
        assertTrue(feedback is Event.Import && model.mayDeliver(feedback))
        model.finishImport(emptyList())
        assertEquals("untouched", child.readText())
        assertTrue(app.tasks.rows.value.isEmpty())
    }

    @Test fun returningPickerCannotImportAfterBackgroundGrantChange() {
        launchPicker()
        model.act(Action.Go(Page.FILES))
        awaitState("directory ready") { it.page == Page.FILES && it.directoryAvailable && !it.loading }
        model.act(Action.Import(ui.directoryTarget))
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

    /** Observe the model's actual reply, including an unexpected transfer instead of an error. */
    private fun fileFeedback(): Event = runBlocking {
        withTimeout(10_000) {
            val next = async(start = CoroutineStart.UNDISPATCHED) { model.events.first() }
            while (!next.isCompleted) {
                main.idle()
                delay(10)
            }
            next.await()
        }
    }

    @Config(shadows = [ListingFileIdentity::class])
    @Test fun previewRequestsAddRecentPathsInOrderAndReopeningDoesNotDuplicateThem() {
        launchPicker()
        val text = ui.items.single { it.mime == "text/plain" }
        val pdf = ui.items.first { it.mime == "application/pdf" }
        assertTrue(app.options.recent.isEmpty())
        fun preview(row: Entry) {
            model.act(Action.Do(Op.OPEN, listOf(row.copy())))
            val reply = fileFeedback()
            assertTrue(reply is Event.Preview)
            assertEquals(row.path, (reply as Event.Preview).path)
            assertEquals(row, reply.target)
            assertTrue(model.mayDeliver(reply))
        }
        preview(text)
        assertEquals(listOf(text.path), app.options.recent)
        preview(pdf)
        assertEquals(listOf(pdf.path, text.path), app.options.recent)
        preview(text)
        val expected = listOf(text.path, pdf.path)
        assertEquals(expected, app.options.recent)
        model.act(Action.Go(Page.RECENT))
        awaitState("recent after preview requests") { it.page == Page.RECENT && !it.loading }
        assertNull(ui.error)
        assertEquals(expected, ui.items.map(Entry::path))
    }

    @Config(shadows = [ListingFileIdentity::class])
    @Test fun previewOfAnEqualSizeAndTimeReplacementCannotCreateARecentVisit() {
        launchPicker()
        val origin = ui
        val text = origin.items.single { it.mime == "text/plain" }
        assertTrue(text.identity.isNotBlank())
        val original = replaceDisplayedSource(text)
        val replacement = File(text.path).readText()
        model.actFrom(origin.accessSession, Action.Do(Op.OPEN, listOf(text)), origin)
        val reply = fileFeedback()
        assertTrue(reply is Event.Message && reply.text.isNotBlank())
        assertTrue(app.options.recent.isEmpty())
        assertEquals("synthetic " + text.name, original.readText())
        assertEquals(replacement, File(text.path).readText())
    }

    @Config(shadows = [ListingFileIdentity::class])
    @Test fun staleShareCannotReattachAnUncheckedFileAndFreshMenuStillSharesOne() {
        launchPicker()
        val pair = ui.items.filter { it.mime == "application/pdf" }
        assertEquals(2, pair.size)
        model.act(Action.Select(pair.mapTo(linkedSetOf()) { it.path }))
        val origin = ui
        val oldShare = Action.Do(Op.SHARE, origin.chosenRows())
        assertEquals(2, oldShare.entries.size)
        val keep = pair.first()
        model.act(Action.Select(setOf(keep.path)))

        model.actFrom(origin.accessSession, oldShare, origin)
        val stale = fileFeedback()
        assertTrue("A stale share emitted ${stale.javaClass.simpleName}",
            stale is Event.Message && stale.text.isNotBlank())
        assertEquals(setOf(keep.path), ui.selected)

        // Opening one file's menu does not require a live selection bar.
        model.act(Action.Select(emptySet()))
        val menu = ui
        assertTrue(menu.selected.isEmpty())
        model.actFrom(menu.accessSession, Action.Do(Op.SHARE, listOf(keep)), menu)
        val fresh = fileFeedback() as Event.Transfer
        assertEquals(Event.Kind.SHARE, fresh.kind)
        assertTrue(model.mayDeliver(fresh))
        val uri = fresh.uris.single()
        assertEquals(keep.path, app.documents.lookup(requireNotNull(uri.lastPathSegment))?.path)
        assertTrue(app.options.recent.isEmpty())
    }

    @Config(shadows = [ListingFileIdentity::class])
    @Test fun pickerSelectAllAcrossNativePagesUsesTheProvidersMimeForExistingChoices() {
        // The native browser may decorate an unknown extension with a specific index hint.
        // The picker and the provider both report the filename-based type instead.
        val unknown = File(volume, "000.wfunknown").apply { writeText("synthetic content") }
        val generic = "application/octet-stream"
        assertEquals(generic, FileFacts.mime(unknown.name))
        val facts = requireNotNull(Boundaries.stat(unknown))
        val row = FileFacts.entry(unknown, volume.path, false, facts.bytes, facts.modified,
            facts.identity, System.currentTimeMillis()).copy(mime = "application/pdf")
        val indexed = runBlocking {
            val batch = app.index.begin(volume.path, full = false)
            app.index.upsert(batch, listOf(row))
            app.index.finish(batch, true)
            requireNotNull(app.index.get(unknown.path))
        }
        assertEquals("application/pdf", indexed.mime)
        assertTrue(indexed.id > 0L)
        // A 72-row page must leave at least one eligible PDF on the next page.
        repeat(70) { File(volume, "gap-$it.txt").writeText("excluded") }
        val wanted = setOf(unknown.path, File(volume, "望测毕业设计甲.pdf").path,
            File(volume, "望测毕业设计乙.pdf").path)
        model = MainModel(app)
        model.configure(true, true, listOf(generic, "application/pdf"))
        awaitState("initial attachment session") { it.granted && it.path == volume.path && !it.loading }
        model.act(Action.Go(Page.FILES))
        awaitState("native files") { it.page == Page.FILES && !it.loading && it.more }
        model.act(Action.Order(Sort.NAME))
        awaitState("first page by name") { it.sort == Sort.NAME && !it.loading && it.more }
        val first = ui.items.single { it.path == unknown.path }
        assertEquals(generic, first.mime)
        assertTrue(ui.items.count { it.path in wanted } < wanted.size)
        model.act(Action.Select(setOf(first.path)))
        assertEquals(setOf(first.path), ui.selected)
        model.act(Action.SelectAll(invert = false))
        awaitState("across-page picker selection") { !it.selecting }
        assertEquals(wanted, ui.selected)
        assertFalse(ui.more)
        val after = ui.items.single { it.path == unknown.path }
        assertEquals("exercise the real optional metadata hit", indexed.id, after.id)
        assertEquals(generic, after.mime)
        model.act(Action.FinishPicking)
        val result = fileFeedback() as Event.Transfer
        assertEquals(Event.Kind.PICK, result.kind)
        assertTrue(model.mayDeliver(result))
        assertEquals(wanted.size, result.uris.size)
        assertEquals(wanted, result.uris.map { app.documents.lookup(requireNotNull(it.lastPathSegment))?.path }.toSet())
    }

    @Config(shadows = [ListingFileIdentity::class])
    @Test fun oldFinishPickingCannotReturnTheUsersNewSelection() {
        launchPicker(pick = true, multiple = true)
        val pdf = ui.items.filter { it.mime == "application/pdf" }
        assertEquals(2, pdf.size)
        model.act(Action.Select(pdf.map(Entry::path).toSet()))
        val both = ui
        assertEquals(2, both.selected.size)
        val one = setOf(pdf.first().path)
        model.act(Action.Select(one))
        assertEquals(one, ui.selected)

        model.actFrom(both.accessSession, Action.FinishPicking, both)
        val stale = fileFeedback()
        assertTrue("Old callback replied with ${stale.javaClass.simpleName}",
            stale is Event.Message && stale.text.isNotBlank())
        assertEquals(one, ui.selected)

        // Only a fresh tap may issue a read-only result. No receiver is started here.
        val current = ui
        model.actFrom(current.accessSession, Action.FinishPicking, current)
        val fresh = fileFeedback()
        assertTrue(fresh is Event.Transfer)
        assertEquals(Event.Kind.PICK, (fresh as Event.Transfer).kind)
        assertEquals(1, fresh.uris.size)
        assertEquals(listOf(pdf.first()), fresh.pickProof)
        assertTrue(model.mayDeliver(fresh))
        assertTrue(app.options.recent.isEmpty())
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

    @Config(shadows = [ListingFileIdentity::class])
    @Test fun pickedMixedTypesReturnOnceAndNeverCreateAnImplicitVisit() {
        model = MainModel(app)
        model.configure(true, true, listOf("text/plain", "application/pdf"))
        awaitState("initial attachment session") { it.granted && it.path == volume.path && !it.loading }
        search("望测", 3)
        val selected = ui.items.distinctBy(Entry::mime)
        assertEquals(2, selected.size)
        model.act(Action.Select(selected.map(Entry::path).toSet()))
        model.act(Action.FinishPicking)
        assertTrue(ui.pickerBusy)
        model.act(Action.FinishPicking)
        val result = fileFeedback() as Event.Transfer
        assertEquals(Event.Kind.PICK, result.kind)
        assertEquals("*/*", result.mime)
        assertEquals(setOf("text/plain", "application/pdf"), result.clipTypes.toSet())
        assertEquals(2, result.uris.distinct().size)
        assertEquals(selected, result.pickProof)
        assertTrue(model.mayDeliver(result))
        assertFalse(model.mayDeliver(result))
        assertFalse(ui.pickerBusy)
        assertTrue(app.options.recent.isEmpty())
        assertTrue(runBlocking { app.index.history() }.isEmpty())
    }

    @Config(shadows = [ListingFileIdentity::class])
    @Test fun cancelledPickerDropsEvenABufferedResultAndFinishesWithoutGrants() {
        launchPicker(pick = true)
        val selected = ui.items.first { it.mime == "application/pdf" }
        model.act(Action.Select(setOf(selected.path)))
        model.act(Action.FinishPicking)
        val result = fileFeedback() as Event.Transfer
        assertTrue(ui.pickerBusy)
        model.act(Action.CancelPicking)
        assertEquals(Event.Finish, fileFeedback())
        assertFalse(model.mayDeliver(result))
        assertTrue(ui.selected.isEmpty())
        assertFalse(ui.pickerBusy)
    }

    @Config(shadows = [ListingFileIdentity::class])
    @Test fun revokedPickerAccessRejectsOldAttachmentsAndKeepsCallerRestrictions() {
        launchPicker(pick = true)
        model.act(Action.Select(setOf(ui.items.first { it.mime == "application/pdf" }.path)))
        model.act(Action.FinishPicking)
        val result = fileFeedback() as Event.Transfer
        authorize(AppOpsManager.MODE_IGNORED)
        assertFalse(model.mayDeliver(result))
        model.foreground(true)
        assertFalse(ui.granted)
        assertEquals(listOf("application/pdf"), ui.pickerTypes)
        model.act(Action.Back)
        assertEquals(Event.Finish, fileFeedback())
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
