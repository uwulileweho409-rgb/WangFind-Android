package com.wangfind.android

import android.net.Uri
import android.os.StatFs
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.wangfind.android.jobs.AlternatePaste
import com.wangfind.android.jobs.Command
import com.wangfind.android.jobs.CommittedMutation
import com.wangfind.android.jobs.OpResult
import com.wangfind.android.jobs.MutationScope
import com.wangfind.android.model.*
import com.wangfind.android.ops.FileOps
import com.wangfind.android.storage.*
import com.wangfind.android.ui.canPreview
import com.wangfind.android.ui.dateOptions
import com.wangfind.android.ui.directoryAvailable
import com.wangfind.android.ui.period
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock

private const val PAGE_SIZE = 72
private const val LOCAL_REFRESH_WINDOW_MS = 25L

/** Ordinary parent notifications refresh only that parent's pane. SyncEngine
 * separately emits an exact open-pane path when an observed ancestor is
 * invalidated, and a committed removal carries the actual removed directory. */
internal fun directoryNeedsRefresh(path: String, parents: Set<File>, removedDirectory: Entry? = null): Boolean =
    path.isNotBlank() && (File(path) in parents ||
        removedDirectory?.dir == true && Boundaries.within(path, removedDirectory.path))

/** Walk components, not every formerly removed file, for each search row. */
internal fun fencedPath(path: String, fences: Set<String>): Boolean {
    var parent = path
    while (parent.isNotEmpty()) {
        if (parent in fences) return true
        parent = parent.substringBeforeLast('/', missingDelimiterValue = "")
    }
    return false
}

private fun Entry.sameNativeAnchor(other: Entry?): Boolean = other != null &&
    path == other.path && root == other.root && dir == other.dir &&
    identity == other.identity && size == other.size && modified == other.modified

/** The displayed version, not its path alone, must match the physical commit.
 * Receipts are scoped by their original path and recorded creation time. */
internal fun Entry.matchesCommittedRemoval(removed: Entry, receipt: Boolean): Boolean {
    if (path != removed.path || dir != removed.dir || size != removed.size) return false
    if (receipt) return identity.isNotBlank() && identity == removed.identity &&
        evidence == removed.evidence && seen == removed.seen && trashPayload == removed.trashPayload
    return root.isNotBlank() && root == removed.root && identity.isNotBlank() &&
        identity == removed.identity && modified == removed.modified
}

/** This is a display verification, never permission to mutate a file or prune
 * the index. An unavailable row is not asserted to be physically deleted. */
internal fun indexedRowStillPresent(row: Entry, volumes: List<Volume>): Boolean = try {
    val volume = volumes.firstOrNull { Boundaries.within(row.path, it.root) }
    if (volume == null || row.root != volume.root) false else {
        val file = Boundaries.checked(File(row.path), volumes, allowRoot = false)
        val fact = Boundaries.stat(file)
        fact != null && fact.directory == row.dir && fact.identity == row.identity &&
            (row.dir || fact.bytes == row.size && fact.modified == row.modified)
    }
} catch (_: java.io.IOException) {
    false
} catch (_: SecurityException) {
    false
} catch (_: android.system.ErrnoException) {
    false
}

/** Retire a stale source filter and its visible rows in the same state emission. */
internal fun UiState.withoutSourceFilter(hasRoots: Boolean): UiState =
    if (filter.source.isEmpty()) this else copy(
        filter = filter.copy(source = ""), items = emptyList(), hints = emptyMap(),
        selected = emptySet(), offPage = emptyList(), more = false, loading = loading || hasRoots,
        error = if (hasRoots) null else error
    )

internal data class Overlay(
    val tasks: Boolean = false,
    val dual: Boolean = false,
    val result: OpResult? = null,
    val alternate: String = "",
    val directoryTarget: DirectoryTarget? = null,
    val neighbors: List<Entry> = emptyList(),
    val nextPage: Boolean = false,
    val loading: Boolean = false,
    val error: String? = null
)

/** A read decoration for testing request lifetime against an actual native page.
 * Production uses the native reader directly. The observer cannot supply a cached list.
 */
internal fun interface DirectoryReadObserver {
    suspend fun beforeDelivery(folder: File, offset: Int)
}

/** UI state is in memory across rotations. Public document IDs never become filesystem input. */
class MainModel internal constructor(
    application: android.app.Application, private val directoryObserver: DirectoryReadObserver?
) : AndroidViewModel(application) {
    constructor(application: android.app.Application) : this(application, null)
    private val app = application as WangFind
    private val mutable = MutableStateFlow(UiState(granted = Volumes.granted(app), loading = true))
    val state = mutable.asStateFlow()
    private val ui get() = mutable.value
    private val _overlay = MutableStateFlow(Overlay())
    internal val overlay = _overlay.asStateFlow()
    private val out = Channel<Event>(Channel.BUFFERED)
    internal val events = out.receiveAsFlow()
    internal val tasks = app.tasks
    private val preferences = app.options
    private val index = app.index
    private val browser = app.sync.browser
    private val sync = app.sync
    private val roots get() = sync.roots.value.orEmpty()
    private var request = 0L
    private var nextTabId = 0
    private val searchCadence = SearchCadence()
    private var listingRevision: Long? = null
    private var nextOffset = 0
    private val historyGate = kotlinx.coroutines.sync.Mutex()
    private var historyRevision = 0L
    private var listing: Job? = null
    private var repair: Job? = null
    private var selectJob: Job? = null
    private var sideJob: Job? = null
    private var sideRequest = 0L
    @Volatile private var permissionSession = 0L
    // Never reuse an ID on clear, remount or regrant while a callback can still reach this model.
    private var nextClipboardRevision = 0L
    private var clipboard: List<Entry> = emptyList()
    private var clipboardProof: Deferred<MutationScope>? = null
    private var pickerJob: Job? = null
    private var pickerClosed = false
    private var origin = Page.HOME
    private var homeFilter = Filter()
    private var searchFilter = Filter()
    private var lastSourceKey = SourceRules.classificationKey()
    private val sortModes = mutableMapOf(Page.FILES to Sort.NAME)
    private var pendingImport: PendingImport? = null
    private var importSetup: Job? = null
    private var boundVolumes: List<Volume> = emptyList()
    private var configured = false
    private var visible = false
    private val watchOwner = Any()
    private val grants = app.storageGrants
    private var grantGeneration = grants.generation.value
    // Known changed source paths for the current authorization lifetime only. An
    // indexed row in this set (or a removed directory's subtree) must be checked
    // against the real object before it can reappear. Never erase an index row
    // merely because it could not be displayed.
    @Volatile private var indexedFences: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private var primaryRefresh: Job? = null
    private var displayCheck: Job? = null
    private val pendingDisplayChecks = linkedMapOf<String, Entry>()
    private var primaryRefreshToken = -1L
    // Debug proof belongs to the requested folder. Coalesced watch events can
    // retire a read, but cannot consume the proof before its replacement lands.
    private var manualRefreshFolder: String? = null
    private var alternateRefresh: Job? = null
    private var alternateRefreshToken = -1L
    private var listingInvalidated = false

    init {
        viewModelScope.launch {
            grants.generation.collect { applyGrantChange() }
        }
        viewModelScope.launch {
            combine(sync.roots, sync.validation) { volumes, _ -> volumes }.collectLatest { volumes ->
                if (volumes == null || volumes != sync.roots.value) return@collectLatest
                val granted = Volumes.granted(app)
                if (volumes.isEmpty() || !granted) {
                    clearStorageState(granted)
                    return@collectLatest
                }
                if (ui.granted && ui.roots.isNotEmpty() && boundVolumes == volumes) return@collectLatest
                permissionSession++
                manualRefreshFolder = null
                stopDisplayChecks()
                indexedFences = ConcurrentHashMap.newKeySet()
                listingInvalidated = false
                importSetup?.cancel()
                pendingImport = null
                stopSelection()
                if (boundVolumes.isNotEmpty() && boundVolumes != volumes) {
                    sideJob?.cancel()
                    _overlay.value = Overlay()
                    discardClipboard()
                    mutable.update {
                        it.copy(clipboard = 0, cut = false, clipboardRevision = 0L, history = emptyList(), usage = Usage())
                    }
                }
                boundVolumes = volumes
                val paths = volumes.associate { it.root to it.label }
                val tabs = (if (ui.tabs.isNotEmpty()) ui.tabs else preferences.tabs).filter { path ->
                    paths.keys.any { Boundaries.within(path, it) }
                }.ifEmpty { listOf(volumes.first().root) }
                val tab = ui.tab.coerceIn(tabs.indices)
                val tabIds = List(tabs.size) { nextTabId++ }
                mutable.update {
                    it.copy(
                        granted = true, accessSession = permissionSession, roots = paths, path = tabs[tab], tabs = tabs, tab = tab, tabIds = tabIds,
                        pickerBusy = false,
                        directoryTarget = null,
                        theme = preferences.theme, density = preferences.density, grid = preferences.grid,
                        showHidden = preferences.hidden, ignored = preferences.ignored, recordSearch = preferences.recordSearch,
                        favorites = preferences.favorites, items = emptyList(), selected = emptySet(), offPage = emptyList(), error = null
                    )
                }
                updateWatchedFolders()
                load(forceLive = ui.page == Page.FILES)
            }
        }
        viewModelScope.launch { sync.progress.collect { p -> mutable.update { if (it.granted) it.copy(scan = p) else it } } }
        viewModelScope.launch {
            sync.sourceLabels.collect { labels ->
                mutable.update { it.copy(sourceLabels = if (it.granted) labels else emptyList()) }
            }
        }
        viewModelScope.launch {
            sync.revision.collectLatest { revision ->
                if (ui.granted && roots.isNotEmpty()) {
                    val session = permissionSession
                    delay(90)
                    if (ui.page.tracksListing()) {
                        refreshListing(ui.page, revision, session)
                    } else if (ui.selected.isEmpty() && !ui.selecting &&
                        ui.page !in listOf(Page.FILES, Page.TRASH, Page.SETTINGS, Page.DUPLICATES)) {
                        load(quiet = true)
                    }
                    // Native directory membership and trash receipts are independent of SQLite.
                    // Watch/commit/session events and explicit local reads own
                    // both panes; unrelated index revisions cannot re-enumerate them.
                }
            }
        }
        viewModelScope.launch { sync.messages.collect { tell(it) } }
        viewModelScope.launch { sync.directoryChanges.collect { directoryChanged(it) } }
        viewModelScope.launch { tasks.commits.collect { consumeCommit(it) } }
        viewModelScope.launch { tasks.progress.collect { p -> mutable.update { if (it.granted && !it.picking) it.copy(job = p) else it } } }
        viewModelScope.launch {
            tasks.retry.collect { retry ->
                mutable.update { if (it.granted && !it.picking) it.copy(retryTicketId = retry?.id) else it }
            }
        }
        viewModelScope.launch {
            tasks.results.collect { result ->
                if (!ui.granted || ui.picking || !Volumes.granted(app)) return@collect
                // submit() already retired its own selection. A late result may belong
                // to another window or precede a newer selection, search, or append.
                mutable.update { it.copy(favorites = preferences.favorites) }
                // Preferences hold the last saved window. They cannot describe a
                // move in this window. Only the physical commit can relocate a tab.
                val native = ui.page == Page.FILES || ui.page == Page.TRASH
                val applies = !native || !result.listingNotified &&
                    (result.failed || result.location == null ||
                        ui.page == Page.FILES && result.location.parent == ui.path)
                if (applies && result.size == null && ((!ui.page.tracksListing() && !native) ||
                        ui.selected.isEmpty() && !ui.selecting && listing?.isActive != true)) {
                    load(quiet = true, forceLive = true)
                }
                if (result.failed || result.recover.isNotEmpty() || result.size != null || result.location != null) {
                    _overlay.update { it.copy(result = result) }
                } else tell(result.message)
                val side = _overlay.value
                if (result.size == null && side.dual && !result.listingNotified &&
                    (result.failed || result.location == null || result.location.parent == side.alternate) &&
                    sideJob?.isActive != true) loadOther()
            }
        }
    }

    fun configure(pick: Boolean, multiple: Boolean, types: List<String>) {
        if (configured) return
        configured = true
        mutable.update {
            it.copy(picking = pick, canPickMany = pick && multiple, job = if (pick) null else it.job,
                pickerTypes = if (pick) types.toList() else emptyList(),
                retryTicketId = if (pick) null else it.retryTicketId)
        }
        // An already-running sync engine can have delivered the initial roots before onCreate.
        if (pick && ui.roots.isNotEmpty()) load()
    }

    private fun clearStorageState(stillGranted: Boolean, retireQueue: Boolean = true) {
        pickerJob?.cancel()
        if (!stillGranted) app.maintenance.update(false)
        permissionSession++
        manualRefreshFolder = null
        stopDisplayChecks()
        request++
        indexedFences = ConcurrentHashMap.newKeySet()
        listingInvalidated = false
        boundVolumes = emptyList()
        sync.window(watchOwner, if (visible) emptySet() else null)
        importSetup?.cancel()
        if (retireQueue) tasks.invalidateAccess()
        listing?.cancel()
        repair?.cancel()
        sideJob?.cancel()
        primaryRefresh?.cancel()
        alternateRefresh?.cancel()
        stopSelection()
        nextOffset = 0
        discardClipboard()
        pendingImport = null
        origin = Page.HOME
        homeFilter = Filter()
        searchFilter = Filter()
        searchCadence.reset()
        listingRevision = null
        _overlay.value = Overlay()
        mutable.value = ui.withoutAccess().copy(
            granted = stillGranted, accessSession = permissionSession, theme = preferences.theme, density = preferences.density,
            sourceLabels = emptyList(),
            error = if (stillGranted) "存储设备暂不可用，请重新连接并刷新。" else null
        )
    }

    /**
     * Also called synchronously at UI and picker handoff boundaries. No queued action can
     * overtake a received AppOps event while its Flow collector is still waiting for main.
     */
    private fun applyGrantChange(): Boolean {
        val current = grants.generation.value
        if (grantGeneration == current) return false
        grantGeneration = current
        // The process observer retires the shared queue once, even with multiple windows.
        clearStorageState(false, retireQueue = false)
        if (visible) {
            if (Volumes.granted(app)) app.maintenance.update(true)
            sync.foreground(true)
        }
        return true
    }

    internal fun mayDeliver(event: Event): Boolean {
        if (pickerClosed) return event == Event.Finish
        if (applyGrantChange()) return false
        if (event is Event.Transfer && event.kind == Event.Kind.PICK) {
            if (!ui.pickerBusy || event.session != permissionSession) return false
            val ready = event.allowedIn(ui, permissionSession) { Volumes.granted(app) }
            mutable.update { it.copy(pickerBusy = false) }
            if (!ready) tell("所选文件或权限已变化，请重新选择")
            return ready
        }
        if (event is Event.Import) {
            val request = pendingImport ?: return false
            if (request.session != event.session) return false
            if (!ui.directoryAvailable || !request.allowedIn(ui, permissionSession) { Volumes.granted(app) }) {
                pendingImport = null
                return false
            }
            return true
        }
        return event.allowedIn(ui, permissionSession) { Volumes.granted(app) }
    }

    private fun requestImport(target: DirectoryTarget?) {
        if (ui.picking || !Volumes.granted(app)) return
        if (pendingImport != null || importSetup?.isActive == true) return
        if (target == null || !ui.directoryAvailable || target != ui.directoryTarget || target.path != ui.path)
            return tell("导入目标不可用，请重新选择文件夹")
        val folder = File(target.path)
        val session = permissionSession
        importSetup = viewModelScope.launch {
            try {
                val guard = withContext(Dispatchers.IO) {
                    MutationScope.captureDirectory(folder, Volumes.list(app), target)
                }
                if (session != permissionSession || ui.picking || !Volumes.granted(app)) return@launch
                if (!ui.directoryAvailable || target != ui.directoryTarget || ui.path != folder.path)
                    return@launch tell("导入目标不可用，请重新选择文件夹")
                pendingImport = PendingImport(folder, session, guard)
                if (out.trySend(Event.Import(session)).isFailure) pendingImport = null
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                tell("导入目标不可用，请重新选择文件夹")
            }
        }
    }

    fun foreground(visible: Boolean) {
        this.visible = visible
        if (applyGrantChange() && visible) return
        if (visible) {
            if (Volumes.granted(app)) app.maintenance.update(true) else clearStorageState(false)
        }
        updateWatchedFolders(resumed = visible)
        if (visible && ui.granted && roots.isNotEmpty()) {
            // A killed process or lost watch must not leave a cached directory
            // visible until maintenance finishes. This checks just the open panes.
            if (ui.page == Page.FILES) {
                reloadCurrent()
                if (_overlay.value.dual) loadOther()
            } else if (ui.page == Page.TRASH) {
                // Re-read the receipt slots on return, never on scanner progress.
                load(quiet = true)
            }
        }
    }

    fun finishImport(uris: List<Uri>) {
        if (applyGrantChange()) return
        val destination = pendingImport ?: return
        pendingImport = null
        if (!destination.allowedIn(ui, permissionSession) { Volumes.granted(app) }) return
        val folder = destination.target
        val guard = destination.guard ?: return
        for (uri in uris.distinct()) {
            if (uri.scheme == "content" && !submit(Command.Incoming(folder, uri, guard))) break
        }
    }

    internal fun tell(text: String) { out.trySend(Event.Message(text)) }

    /** Only the open directory panes request watch coverage. This does not
     * recursively scan their descendants; SyncEngine owns deferred index repair. */
    private fun updateWatchedFolders(resumed: Boolean = false) {
        if (!visible) return sync.window(watchOwner, null)
        val folders = linkedSetOf<File>()
        if (ui.page == Page.FILES && ui.granted && ui.path.isNotBlank()) {
            folders.add(File(ui.path))
            val side = _overlay.value
            if (side.dual && side.alternate.isNotBlank()) folders.add(File(side.alternate))
        }
        sync.window(watchOwner, folders, resumed)
    }

    override fun onCleared() {
        sync.window(watchOwner, null)
        super.onCleared()
    }

    // These checks are deliberately independent of the global index revision.
    // A filesystem event or physical commit retires an older read immediately,
    // even if its SQLite snapshot has finished and the index has not changed.
    private fun retirePrimary() {
        listing?.cancel()
        repair?.cancel()
        selectJob?.cancel()
        selectJob = null
        request++
        listingRevision = null
        listingInvalidated = true
    }

    // The old read is cancelled before coalescing. A burst of commits removes
    // known rows immediately, with at most one replacement read per short window.
    private fun schedulePrimaryReload() {
        primaryRefreshToken = request
        if (primaryRefresh?.isActive == true) return
        primaryRefresh = viewModelScope.launch {
            delay(LOCAL_REFRESH_WINDOW_MS)
            if (request == primaryRefreshToken && ui.granted && canDeliverRead()) {
                load(quiet = true, forceLive = true)
            }
        }
    }

    private fun reloadCurrent(manual: Boolean = false) {
        retirePrimary()
        if (BuildConfig.DEBUG && manual && ui.page == Page.FILES) manualRefreshFolder = ui.path
        mutable.update { it.copy(selecting = false) }
        schedulePrimaryReload()
    }

    private fun retireAlternate() {
        sideRequest++
        sideJob?.cancel()
    }

    private fun scheduleAlternateReload() {
        alternateRefreshToken = sideRequest
        if (alternateRefresh?.isActive == true) return
        alternateRefresh = viewModelScope.launch {
            delay(LOCAL_REFRESH_WINDOW_MS)
            if (sideRequest == alternateRefreshToken && _overlay.value.dual) loadOther()
        }
    }

    private fun stopDisplayChecks() {
        displayCheck?.cancel()
        displayCheck = null
        pendingDisplayChecks.clear()
    }

    /** Quickly retire uncertain indexed rows using the filesystem, even when
     * the index writer is busy. Only the old displayed Entry instance can be
     * removed here; a freshly delivered same-path version is never erased by
     * an earlier validation result. This does not alter the index or files. */
    private fun verifyDisplayed(rows: List<Entry>) {
        if (rows.isEmpty()) return
        // Main-thread callbacks may fan out during an extraction or a multi-file
        // commit. Keep at most one active read and one pending check per path.
        for (row in rows) pendingDisplayChecks[row.path] = row
        if (displayCheck?.isActive == true) return
        val session = permissionSession
        val volumes = roots.toList()
        displayCheck = viewModelScope.launch {
            while (pendingDisplayChecks.isNotEmpty()) {
                delay(LOCAL_REFRESH_WINDOW_MS)
                val batch = ui.items.filter { pendingDisplayChecks[it.path] === it }
                pendingDisplayChecks.clear()
                if (batch.isEmpty()) continue
                val invalid = withContext(Dispatchers.IO) {
                    batch.filterNot {
                        ensureActive()
                        indexedRowStillPresent(it, volumes)
                    }.associateBy { it.path }
                }
                if (session != permissionSession || roots != volumes || !canDeliverRead()) return@launch
                if (invalid.isEmpty()) continue
                mutable.update { old ->
                    val shown = old.items.filterNot { row ->
                        row === invalid[row.path] && row.path !in pendingDisplayChecks
                    }
                    if (shown.size == old.items.size) old else {
                        val paths = shown.mapTo(hashSetOf()) { it.path }
                        old.copy(items = shown, selected = old.retainedSelection(shown) + old.offPage.map { it.path },
                            hints = old.hints.filterKeys { it in paths })
                    }
                }
            }
        }
    }

    private fun directoryChanged(folders: Set<File>) {
        if (folders.isEmpty() || !visible || !ui.granted || roots.isEmpty() || !canDeliverRead()) return
        if (ui.page == Page.FILES && directoryNeedsRefresh(ui.path, folders)) {
            reloadCurrent()
        } else if (ui.page == Page.HOME || ui.page == Page.SEARCH) {
            val affected = ui.items.filter { row ->
                folders.any { File(row.path).parent == it.path || Boundaries.within(row.path, it.path) }
            }
            if (affected.isNotEmpty()) {
                indexedFences.addAll(affected.map { it.path })
                reloadCurrent()
                verifyDisplayed(affected)
            }
        }
        val side = _overlay.value
        if (side.dual && directoryNeedsRefresh(side.alternate, folders)) {
            retireAlternate()
            scheduleAlternateReload()
        }
    }

    /** Receipts identify exact items. An unkeyed/badly mismatched source is
     * not assumed to be the same file; a native read will decide membership. */
    private fun consumeCommit(event: CommittedMutation) {
        if (applyGrantChange() || !ui.granted || roots.isEmpty() || !Volumes.granted(app) ||
            !tasks.isCurrentCommit(event)) return
        val removed = event.removed
        val receipt = event.op == Op.PURGE || event.op == Op.RESTORE
        if (removed != null && !receipt) indexedFences.add(removed.path)
        if (removed != null && event.movedTo != null) {
            fun relocate(path: String): String = if (Boundaries.within(path, removed.path))
                event.movedTo + path.substring(removed.path.length) else path
            val tabs = ui.tabs.map(::relocate)
            if (tabs != ui.tabs && ui.tab in tabs.indices) {
                if (ui.page == Page.FILES && tabs[ui.tab] != ui.path)
                    openPage(Page.FILES, tabs = tabs, forceLive = true)
                else mutable.update { it.copy(tabs = tabs, path = tabs[it.tab]) }
            }
            val side = _overlay.value
            if (side.dual && relocate(side.alternate) != side.alternate) navigateOther(relocate(side.alternate))
        }
        val page = ui.page
        val primary = when (page) {
            Page.FILES -> directoryNeedsRefresh(ui.path, event.parents, removed.takeUnless { receipt })
            Page.TRASH -> receipt || event.added != null
            Page.HOME, Page.SEARCH, Page.RECENT, Page.FAVORITES, Page.DUPLICATES, Page.STORAGE -> !receipt ||
                event.op == Op.RESTORE
            Page.SETTINGS -> false
        }
        if (primary) {
            retirePrimary()
            mutable.update { old ->
                val remaining = if (removed == null || receipt != (old.page == Page.TRASH)) old.items
                    else old.items.filterNot { it.matchesCommittedRemoval(removed, receipt) }
                // The old displayed row, not merely its path, identifies the removed
                // object. Same-path replacement rows retain their own identity.
                val shown = if (old.page == Page.TRASH && event.added != null &&
                    remaining.none { it.path == event.added.path }) listOf(event.added) + remaining else remaining
                val paths = shown.mapTo(hashSetOf()) { it.path }
                old.withRows(shown, keepOutside = true, removed = removed).copy(selecting = false,
                    hints = old.hints.filterKeys { it in paths })
            }
            // Comparing duplicates reads file bodies. The result collector reloads
            // once the task ends. During a batch only retire the removed rows.
            if (page != Page.DUPLICATES || tasks.progress.value == null) schedulePrimaryReload()
            if (removed != null && !receipt && page != Page.FILES) {
                verifyDisplayed(ui.items.filter { row ->
                    if (removed.dir) Boundaries.within(row.path, removed.path) else row.path == removed.path
                })
            }
        }
        val side = _overlay.value
        if (side.dual && directoryNeedsRefresh(side.alternate, event.parents, removed.takeUnless { receipt })) {
            retireAlternate()
            _overlay.update { old ->
                old.copy(neighbors = if (removed == null || receipt) old.neighbors else
                    old.neighbors.filterNot { it.matchesCommittedRemoval(removed, false) })
            }
            scheduleAlternateReload()
        }
    }

    private suspend fun nativePage(
        folder: File, volumes: List<Volume>, sort: Sort, showHidden: Boolean, limit: Int, offset: Int,
        onDirectory: ((DirectoryTarget?) -> Unit)? = null
    ): List<Entry> {
        val rows = browser.displayPage(folder, volumes, sort, showHidden, limit, offset, forceLive = true,
            onDirectory = onDirectory)
        directoryObserver?.beforeDelivery(folder, offset)
        // A mount or grant can disappear before the observer reaches main.
        // SQLite availability is not part of this native-directory contract.
        if (Volumes.list(app) != volumes) throw CancellationException("存储设备已变化")
        return MutationScope.bindReadKeys(rows, volumes)
    }

    private data class Slice(
        val rows: List<Entry> = emptyList(),
        val history: List<String>? = null,
        val usage: Usage? = null,
        val more: Boolean = false,
        val hints: Map<String, MatchHints> = emptyMap(),
        val listingRevision: Long? = null,
        val repairRows: List<Entry> = rows,
        val appended: Boolean = false,
        val directoryTarget: DirectoryTarget? = null
    )

    private fun Page.tracksListing() = this == Page.HOME || this == Page.SEARCH

    // collectLatest owns only the wait. A later revision can replace that wait without
    // cancelling the user's read, an append, or a refresh already running in viewModelScope.
    private suspend fun refreshListing(page: Page, revision: Long, session: Long) {
        var attempted: Long? = null
        while (session == permissionSession && ui.granted && roots.isNotEmpty() && ui.page == page &&
            revision == sync.revision.value && revision != listingRevision) {
            val running = listing
            when {
                running != null && running.isActive -> running.join()
                attempted == request -> return // Do not retry the same failure in a loop.
                ui.loading || ui.selecting || ui.selected.isNotEmpty() -> state.first {
                    !it.granted || it.page != page || !it.loading && !it.selecting && it.selected.isEmpty()
                }
                else -> {
                    if (applyGrantChange()) return
                    load(quiet = true)
                    attempted = request
                }
            }
        }
    }

    // Some devices delay or omit AppOps callbacks. Retire the session even when
    // a completed read is the first thing to notice a revoked grant.
    private fun canDeliverRead(): Boolean {
        if (applyGrantChange()) return false
        if (Volumes.granted(app)) return true
        if (ui.granted) clearStorageState(false)
        return false
    }

    // QueryAccess can cancel a SQLite snapshot when a volume disappears and
    // returns before StateFlow delivers the intermediate root list. A superseded
    // request or a user cancellation must never clear the newer/accepted rows.
    private fun interruptedListing(token: Long) {
        if (token != request || !canDeliverRead()) return
        // This read ended with a visible error. A later watcher is no longer
        // coalescing the click. Superseded reads never reach this point.
        if (BuildConfig.DEBUG) manualRefreshFolder = null
        listingRevision = null
        nextOffset = 0
        mutable.update {
            it.copy(items = emptyList(), selected = emptySet(), offPage = emptyList(), hints = emptyMap(), history = emptyList(),
                usage = Usage(), directoryTarget = null, loading = false, more = false, error = "存储设备已变化，请刷新后重试。")
        }
    }

    private fun load(
        more: Boolean = false, typing: Boolean = false, quiet: Boolean = false, forceLive: Boolean = false
    ) {
        val snapshot = ui
        if (snapshot.selecting && (more || quiet)) return
        if (snapshot.selecting) stopSelection()
        // During refresh coalescing the old page is still visible and loading
        // may be false. An end-of-list callback must not retire the queued read.
        if (!snapshot.granted || roots.isEmpty() ||
            more && (listingInvalidated || snapshot.loading || !snapshot.more)) return
        val staleOffset = more && snapshot.page.tracksListing() && listingRevision != sync.revision.value
        // The sort may have changed underneath an offset. Replace the bounded
        // prefix in one query, never splice together two orderings. A verified
        // selection survives this read even if some rows move to another page.
        val rebase = staleOffset && !snapshot.picking && nextOffset + PAGE_SIZE < MAX_SELECTED &&
            snapshot.selected.isNotEmpty() && snapshot.chosenRows().let { held ->
                held.size == snapshot.selected.size && held.all { it.identity.isNotBlank() }
            }
        if (staleOffset && !rebase) {
            // Offset belongs to the old ordering. The revision collector reloads page one
            // when the selection is cleared, without replacing the user's selection.
            if (snapshot.selected.isNotEmpty()) tell("列表已变化，结束选择后将自动更新")
            return
        }
        listing?.cancel()
        repair?.cancel()
        val token = ++request
        val manualRefresh = BuildConfig.DEBUG && quiet && forceLive && snapshot.page == Page.FILES &&
            manualRefreshFolder == snapshot.path
        if (!manualRefresh) manualRefreshFolder = null
        // A live directory can reorder between pages (including when index
        // metadata becomes available). Replace one coherent ordered prefix
        // rather than splice different snapshots in the normal window.
        val prefix = rebase || more && snapshot.page == Page.FILES && nextOffset + PAGE_SIZE < MAX_SELECTED
        val offset = if (more && !prefix) nextOffset else 0
        // Refresh the loaded window in one ordered read. A passive search rebase
        // without an identifiable page boundary starts again from page one after
        // selection ends. Explicit reads and verified windows retain their depth.
        val pageSize = when {
            prefix -> nextOffset + PAGE_SIZE
            quiet && !forceLive && snapshot.page == Page.SEARCH && snapshot.selected.isEmpty() &&
                snapshot.items.lastOrNull()?.identity.isNullOrBlank() -> PAGE_SIZE
            quiet && snapshot.page !in setOf(Page.STORAGE, Page.DUPLICATES, Page.SETTINGS) ->
                nextOffset.coerceIn(PAGE_SIZE, MAX_SELECTED - 1)
            else -> PAGE_SIZE
        }
        val historySnapshot = historyRevision
        val session = permissionSession
        val volumes = roots.toList()
        val inherited = if (more && !prefix) snapshot.items else emptyList()
        val keep = more || quiet
        if (!keep) stopDisplayChecks()
        val wait = if (typing) searchCadence.waitMillis(snapshot.query, SystemClock.uptimeMillis()) else 0L
        mutable.update {
            it.copy(
                // Keep a paged list marked as such until its replacement arrives.
                // Otherwise the selection header offers a single-page "select all".
                loading = !quiet || it.items.isEmpty() || it.more, error = null,
                items = if (keep) it.items else emptyList(),
                hints = if (keep) it.hints else emptyMap(),
                selected = if (keep) it.selected else emptySet(),
                offPage = if (keep) it.offPage else emptyList(),
                more = keep && it.more
            )
        }
        // A very fast read can finish inside Main.immediate before the action
        // returns. Publish the new criteria and cleared rows first, then dispatch
        // replacement reads on the next main-loop turn without adding a timer.
        // This also covers cached queries, filters and order/visibility changes.
        listing = viewModelScope.launch(if (keep) Dispatchers.Main.immediate else Dispatchers.Main) {
            try {
                val result = withContext(Dispatchers.IO) {
                    if (wait > 0) delay(wait)
                    if (more && !prefix && snapshot.page == Page.FILES && offset > 0) {
                        // Very deep directories retain bounded paging. Check the
                        // previous page's terminal anchor in the same native
                        // read before accepting a new offset.
                        var target: DirectoryTarget? = null
                        val all = nativePage(File(snapshot.path), volumes, snapshot.sort,
                            snapshot.showHidden, pageSize + 2, offset - 1) { target = it }
                        if (target != snapshot.directoryTarget ||
                            all.firstOrNull()?.sameNativeAnchor(snapshot.items.lastOrNull()) != true) {
                            read(snapshot.copy(focusedPath = null), volumes, 0, MAX_SELECTED - 1)
                        } else Slice(pickerRows(snapshot, all.drop(1).take(pageSize)),
                            more = all.size > pageSize + 1, appended = true, directoryTarget = target)
                    } else read(snapshot, volumes, offset, pageSize)
                }
                if (token != request || session != permissionSession || roots != volumes ||
                    !canDeliverRead()) return@launch
                // A new list may be paged or selected as a whole. An existing
                // single-file action never waits for this read.
                listingInvalidated = false
                val resetDeep = more && !prefix && snapshot.page == Page.FILES && !result.appended
                if (!more || prefix || resetDeep) listingRevision = result.listingRevision
                nextOffset = if (resetDeep) MAX_SELECTED - 1 else offset + pageSize
                val rows = ((if (resetDeep) emptyList() else inherited) + result.rows).distinctBy { it.path }
                mutable.update {
                    // An offset append carries the original prefix untouched. Don't
                    // discard its selection merely because those rows have no inode.
                    // A rebase, or an off-page selection entering the window, still
                    // needs the normal replacement and readiness checks.
                    val appended = inherited.isNotEmpty() && !resetDeep && it.offPage.isEmpty()
                    val next = if (appended) it.copy(items = rows) else it.withRows(rows, keepOutside = result.more)
                    next.copy(
                        listingGeneration = token, directoryTarget = result.directoryTarget,
                        hints = if (more && !prefix && !resetDeep) it.hints + result.hints else result.hints,
                        history = if (!it.recordSearch || !preferences.recordSearch) emptyList()
                            else result.history?.takeIf { historySnapshot == historyRevision } ?: it.history,
                        usage = result.usage ?: it.usage,
                        more = result.more, loading = false, error = null
                    )
                }
                if (BuildConfig.DEBUG && manualRefresh) {
                    manualRefreshFolder = null
                    // No paths or file metadata. The device gate pairs this successful
                    // native delivery with the toolbar click, never a watch event.
                    android.util.Log.i("WFRefresh", "read-complete request=$token count=${rows.size}")
                }
                // Keep validation off the first-frame path. Do not let a revision caused
                // by the repair recursively enqueue another repair of an unreadable parent.
                if ((!quiet || forceLive) && snapshot.page in listOf(Page.HOME, Page.SEARCH) &&
                    result.repairRows.isNotEmpty()) {
                    repair = viewModelScope.launch {
                        if (!forceLive) delay(200)
                        val parents = withContext(Dispatchers.IO) {
                            staleParents(result.repairRows, volumes) { Volumes.granted(app) }
                        }
                        if (parents.isNotEmpty() && request == token && canDeliverRead() && volumes == roots) {
                            sync.refreshDirectories(parents)
                        }
                    }
                }
            } catch (e: CancellationException) {
                if (isActive) interruptedListing(token)
                throw e
            } catch (_: Exception) {
                if (request == token && canDeliverRead()) {
                    if (BuildConfig.DEBUG && manualRefresh) manualRefreshFolder = null
                    val text = when (snapshot.page) {
                        Page.FILES -> "目录不可访问或已移动，请返回上一级。"
                        Page.DUPLICATES -> "无法继续比较文件，请检查授权及存储状态。"
                        else -> "暂时无法读取，请检查存储授权或刷新索引。"
                    }
                    mutable.update {
                        if (snapshot.page == Page.FILES) it.copy(items = emptyList(), selected = emptySet(), offPage = emptyList(),
                            hints = emptyMap(), directoryTarget = null, loading = false, more = false, error = text)
                        else it.copy(loading = false, error = text)
                    }
                }
            }
        }
    }

    private suspend fun read(
        s: UiState, volumes: List<Volume>, offset: Int, pageSize: Int = PAGE_SIZE
    ): Slice {
        if (!Volumes.granted(app)) throw SecurityException()
        // Sample on the worker after input coalescing. An append cannot vouch for earlier pages.
        val revision = if (s.page.tracksListing() && offset == 0) sync.revision.value else null
        val filter = if (s.filter.label in dateOptions) s.filter.period(s.filter.label) else s.filter
        var target: DirectoryTarget? = null
        val list = when (s.page) {
            Page.HOME, Page.SEARCH -> {
                if (s.page == Page.SEARCH && s.query.isBlank() && filter == Filter()) {
                    return Slice(history = if (s.picking || !s.recordSearch || !preferences.recordSearch) emptyList()
                        else index.history(),
                        listingRevision = revision)
                }
                index.search(
                    if (s.page == Page.SEARCH) s.query else "", s.sort, pageSize + 1, offset,
                    inbox = s.page == Page.HOME, from = filter.from, until = filter.until,
                    kind = filter.kind, source = filter.source, showHidden = s.showHidden,
                    allowPending = !s.picking
                )
            }
            Page.FILES -> nativePage(File(s.path), volumes, s.sort, s.showHidden, pageSize + 1, offset) { target = it }
            Page.RECENT -> browser.saved(
                preferences.recent, volumes, s.showHidden, pageSize + 1, offset
            )
            Page.FAVORITES -> browser.saved(
                preferences.favorites, volumes, s.showHidden, pageSize + 1, offset,
                // The default is the user's saved order, independent of file timestamps.
                sort = s.sort.takeUnless { it == Sort.NEWEST }
            )
            Page.TRASH -> if (s.picking) emptyList() else {
                val context = currentCoroutineContext()
                val ops = FileOps(volumes.map { it.dir }, File(app.filesDir, "recovery"),
                    cancelled = { !context.isActive })
                ops.listTrash().drop(offset).take(pageSize + 1).map(Browser::trash)
            }
            Page.DUPLICATES -> return Slice(MutationScope.bindReadKeys(duplicates(index, volumes), volumes))
            Page.STORAGE -> {
                val stats = index.stats()
                val folders = index.largestFolders(30)
                val storage = volumes.mapNotNull { runCatching { StatFs(it.root) }.getOrNull() }
                return Slice(usage = Usage(storage.sumOf { it.totalBytes }, storage.sumOf { it.availableBytes },
                    stats.count, stats.kinds, folders.map { it.path to it.bytes }))
            }
            Page.SETTINGS -> return Slice()
        }
        val repairRows = list.take(pageSize)
        val fences = indexedFences
        val rows = if (s.page == Page.HOME || s.page == Page.SEARCH) {
            repairRows.filter { row ->
                !fencedPath(row.path, fences) || indexedRowStillPresent(row, volumes)
            }.toMutableList()
        } else repairRows.toMutableList()
        val focus = s.focusedPath
        if (s.page == Page.FILES && offset == 0 && focus != null && rows.none { it.path == focus } &&
            File(focus).parent == s.path && (s.showHidden || !File(focus).name.startsWith("."))) {
            MutationScope.bindReadKeys(browser.saved(listOf(focus), volumes), volumes)
                .singleOrNull()?.let { rows.add(0, it) }
        }
        val hints = if (s.page == Page.SEARCH && s.query.isNotBlank()) index.matchHints(s.query, rows) else emptyMap()
        // Keep folders navigable and show other file types as unavailable in picker mode.
        val shown = pickerRows(s, if (s.page == Page.FILES || s.page == Page.TRASH) rows
            else MutationScope.bindReadKeys(rows, volumes, s.query.takeIf { s.page == Page.SEARCH }))
        return Slice(shown, more = list.size > pageSize, hints = hints,
            listingRevision = revision, repairRows = repairRows, directoryTarget = target)
    }

    private fun pickerRows(state: UiState, rows: List<Entry>): List<Entry> =
        if (!state.picking) rows else rows.map { row ->
            if (row.dir || row.pending) return@map row
            // The caller sees the document provider's type even if MediaStore has a stale hint.
            val mime = FileFacts.mime(row.name)
            when {
                !AttachmentTypes.accepts(state.pickerTypes, mime) ->
                    row.copy(mime = mime, pending = true, incompatible = true)
                mime != row.mime -> row.copy(mime = mime)
                else -> row
            }
        }

    private fun saveTabs(
        tabs: List<String>, tab: Int, focus: String? = null, tabIds: List<Int> = ui.tabIds
    ) {
        if (tabs.isEmpty() || tab !in tabs.indices) return
        if (!ui.picking) preferences.tabs = tabs
        openPage(Page.FILES, focus, tabs, tab, tabIds = tabIds)
    }

    private fun browse(path: String, newTab: Boolean = false, focus: String? = null) {
        if (ui.roots.keys.none { Boundaries.within(path, it) }) {
            tell("该存储位置当前不可用")
            return
        }
        val tabs = ui.tabs.toMutableList()
        if (newTab && tabs.size >= 12) {
            tell("最多同时打开 12 个标签页")
            return
        }
        if (newTab || tabs.isEmpty()) {
            tabs.add(path)
            saveTabs(tabs, tabs.lastIndex, focus, ui.tabIds + nextTabId++)
        } else {
            tabs[ui.tab] = path
            saveTabs(tabs, ui.tab, focus)
        }
    }

    private fun openPage(
        page: Page, focus: String? = null, tabs: List<String> = ui.tabs, tab: Int = ui.tab,
        forceLive: Boolean = false, tabIds: List<Int> = ui.tabIds
    ) {
        if (ui.picking && page in setOf(Page.TRASH, Page.SETTINGS, Page.DUPLICATES, Page.STORAGE)) {
            tell("完成选择后可用")
            return
        }
        if (page != ui.page) {
            if (ui.page in listOf(Page.HOME, Page.FILES, Page.SEARCH, Page.STORAGE)) origin = ui.page
            if (page != Page.FILES) closeDual()
        }
        val selectedFilter = when (page) {
            Page.HOME -> homeFilter
            Page.SEARCH -> searchFilter
            else -> Filter()
        }
        mutable.update {
            it.copy(page = page, filter = selectedFilter, focusedPath = focus, sort = sortModes[page] ?: Sort.NEWEST,
                tabs = tabs, tab = tab, tabIds = tabIds, path = tabs.getOrNull(tab) ?: it.path, directoryTarget = null,
                selected = emptySet(), offPage = emptyList(), items = emptyList(), hints = emptyMap(), more = false,
                loading = true, error = null)
        }
        updateWatchedFolders()
        load(forceLive = forceLive)
    }

    private fun stopSelection() {
        selectJob?.cancel()
        selectJob = null
        mutable.update { it.copy(selecting = false) }
    }

    private fun allowed(entry: Entry, picking: Boolean): Boolean =
        !entry.pending && !entry.incompatible &&
            (!picking || !entry.dir && AttachmentTypes.accepts(ui.pickerTypes, entry.mime))

    private fun selectAll(invert: Boolean) {
        val current = ui
        if (current.selecting || current.picking && !current.canPickMany) return
        if (listingInvalidated || current.loading || listing?.isActive == true) return tell("列表正在更新，原选择未变，请稍后重试")
        if (current.error != null) return tell("读取未完成，原选择未变，请刷新后重试")
        val version = sync.revision.value
        if (current.page.tracksListing() && listingRevision != version) {
            return tell(if (current.selected.isNotEmpty()) "列表已变化，结束选择后将自动更新"
                else "列表已变化，请稍后重试")
        }
        val volumes = roots.toList()
        val next = nextOffset
        listing?.cancel()
        repair?.cancel()
        val token = ++request
        mutable.update { it.copy(selecting = true) }
        selectJob = viewModelScope.launch {
            val hints = current.hints.toMutableMap()
            var offset = next
            try {
                val (items, paths) = withContext(Dispatchers.IO) {
                    val trash = current.page == Page.TRASH
                    if (current.page == Page.FILES || trash) {
                        // Each trash page enumerates all slots. Read one fresh list so an
                        // earlier restore cannot shift offsets underneath the selection.
                        val rows = if (trash) {
                            val slice = read(current, volumes, 0, MAX_SELECTED)
                            if (slice.more) throw SelectionLimit()
                            if (Volumes.list(app) != volumes) throw SelectionChanged()
                            slice.rows
                        } else nativePage(File(current.path), volumes, current.sort,
                            current.showHidden, MAX_SELECTED + 1, 0)
                        if (rows.size > MAX_SELECTED) throw SelectionLimit()
                        val shown = pickerRows(current, rows)
                        val old = current.items.associateBy { it.path }
                        val byPath = rows.associateBy { it.path }
                        // Selection may have been confirmed before a missed
                        // filesystem event. Do not silently select a replacement
                        // or invert against a different loaded membership.
                        if (old.values.any { before ->
                                val now = byPath[before.path]
                                if (trash) now == null || !before.sameActionTarget(now)
                                else now == null || before.dir != now.dir || before.size != now.size ||
                                    before.modified != now.modified || before.identity != now.identity ||
                                    before.root != now.root || before.readKey?.physical != now.readKey?.physical
                            } || current.retainedSelection(shown) != current.selected) throw SelectionChanged()
                        offset = rows.size
                        selectAcrossPages(current.selected, invert, shown, false,
                            { allowed(it, current.picking) }) { throw SelectionChanged() }
                    } else selectAcrossPages(current.selected, invert, current.items, current.more,
                        { allowed(it, current.picking) }) {
                        val slice = read(current.copy(focusedPath = null), volumes, offset)
                        offset += PAGE_SIZE
                        hints.putAll(slice.hints)
                        // The located row can be pinned before its own natural page.
                        val page = slice.rows.filterNot { it.path == current.focusedPath }
                        page to slice.more
                    }
                }
                if (token != request || !canDeliverRead()) return@launch
                if (current.page.tracksListing() && version != sync.revision.value) throw SelectionChanged()
                if (current.offPage.isNotEmpty() && current.retainedSelection(items) != current.selected)
                    throw SelectionChanged()
                if (current.picking && paths.size > MAX_ATTACHMENTS)
                    return@launch tell("一次最多选择 $MAX_ATTACHMENTS 个附件，已保留原选择")
                nextOffset = offset
                mutable.update { it.copy(items = items, listingGeneration = token, hints = hints,
                    selected = paths, offPage = emptyList(), more = false) }
            } catch (e: CancellationException) {
                if (isActive) interruptedListing(token)
                throw e
            } catch (_: SelectionLimit) {
                if (token == request && canDeliverRead()) tell("超过 $MAX_SELECTED 项，已保留原选择。请缩小范围再试。")
            } catch (_: Exception) {
                if (token == request && canDeliverRead()) tell("列表已变化或不可读，原选择未变，请刷新后重试")
            } finally {
                if (request == token) mutable.update { it.copy(selecting = false) }
            }
        }
    }

    // Apply the criteria and retire the old page in a single StateFlow emission.
    // Do not erase a no-volume error when a replacement read cannot start.
    private fun UiState.forNewCriteria() = copy(
        items = emptyList(), hints = emptyMap(), selected = emptySet(), offPage = emptyList(), more = false,
        loading = loading || roots.isNotEmpty(), error = if (roots.isEmpty()) error else null
    )

    private fun changeSearch(query: String = ui.query, hidden: Boolean = ui.showHidden, typing: Boolean = false) {
        val sort = sortModes[Page.SEARCH] ?: Sort.NEWEST
        val current = ui
        if (current.page == Page.SEARCH && current.query == query && current.filter == searchFilter &&
            current.sort == sort && current.showHidden == hidden && current.error == null &&
            (current.selected.isNotEmpty() || listing?.isActive == true || listingRevision == sync.revision.value)) return
        // Never publish new criteria with the previous list, even to a synchronous state collector.
        mutable.update {
            it.copy(page = Page.SEARCH, query = query, filter = searchFilter, sort = sort, showHidden = hidden)
                .forNewCriteria()
        }
        updateWatchedFolders()
        load(typing = typing)
    }

    /** The storage session is independent of search requests, sort order and row objects. */
    internal fun actFrom(session: Long, action: Action, origin: UiState? = null) {
        if (session != permissionSession) {
            if (action is Action.Do) tell("存储授权或设备已变化，请重新选择")
            return
        }
        // Ignore queued taps from a retired selection bar, including a share
        // that would otherwise expose an attachment the user just unchecked.
        // Menus and confirmed operations do not require the rows to remain visible.
        if (action is Action.Do && (action.op == Op.RESTORE || action.op == Op.SHARE) &&
            origin != null && origin.selected.isNotEmpty() && origin.selected != ui.selected) {
            if (action.op == Op.SHARE) tell("选择已变化，请确认当前选择后再分享")
            return
        }
        if (action == Action.FinishPicking && origin != null) {
            // The result belongs to the selection shown at the tap. A later
            // valid selection cannot authorize returning different documents.
            if (!origin.picking || !ui.picking || origin.selected.isEmpty() ||
                origin.selected != ui.selected || origin.retainedSelection(ui.items) != origin.selected)
                return tell("已选文件发生变化，请确认当前选择后再发送")
        }
        if (action is Action.Select && origin != null && action.paths.isNotEmpty()) {
            // Bulk and toggle events contain paths. Compare the rows the user
            // saw with positive evidence, including previously selected files.
            val seen = origin.items.filter { it.path in action.paths } +
                origin.offPage.filter { it.path in action.paths }
            if (seen.conflictWith(ui.items) != null)
                return tell("所选文件已被替换或修改，未更改选择")
        }
        act(action)
    }

    fun act(action: Action) {
        if (pickerClosed) return
        if (ui.picking && (action == Action.CancelPicking ||
                action == Action.Back && (ui.pickerBusy || !ui.granted))) {
            pickerClosed = true
            pickerJob?.cancel()
            stopSelection()
            mutable.update { it.copy(pickerBusy = false, selected = emptySet(), offPage = emptyList()) }
            out.trySend(Event.Finish)
            return
        }
        if (ui.pickerBusy) return
        if (applyGrantChange() && action != Action.Back && action != Action.Grant) return
        if (ui.selecting && action != Action.Back && action != Action.CancelSelectionLoad) return
        if (action == Action.Back) return back()
        if (action == Action.SourceRulesChanged || action == Action.RefreshSourceClassification) {
            // Rename/delete can invalidate the current source filter. Update both saved
            // filters and the visible criteria; an icon-only edit leaves criteria intact.
            val key = SourceRules.classificationKey()
            if (key != lastSourceKey) {
                lastSourceKey = key
                homeFilter = homeFilter.copy(source = "")
                searchFilter = searchFilter.copy(source = "")
                if (ui.page in listOf(Page.HOME, Page.SEARCH) && ui.filter.source.isNotEmpty()) {
                    listing?.cancel()
                    request++
                    listingRevision = null
                    mutable.update { it.withoutSourceFilter(roots.isNotEmpty()) }
                    load()
                }
            }
            if (!ui.granted) tell("来源规则已保存，授权存储后将更新分类")
            else sync.sourceRulesChanged(force = action == Action.RefreshSourceClassification)
            return
        }
        if (action == Action.Grant) {
            out.trySend(Event.Permission)
            return
        }
        if (!ui.granted) return
        when (action) {
            Action.Back, Action.Grant, Action.CancelPicking, Action.SourceRulesChanged, Action.RefreshSourceClassification -> Unit
            is Action.Go -> openPage(action.page)
            Action.Tasks -> if (!ui.picking) _overlay.update { it.copy(tasks = true) }
            Action.Dual -> if (!ui.picking) toggleDual()
            is Action.Browse -> browse(action.path)
            is Action.Search -> {
                if (ui.page != Page.SEARCH) {
                    closeDual()
                    origin = ui.page
                    searchFilter = Filter()
                    searchCadence.reset()
                }
                if (action.clearFilters) searchFilter = Filter()
                changeSearch(action.query.boundedSearch(), typing = true)
            }
            is Action.ApplyFilter -> {
                when (ui.page) {
                    Page.HOME -> homeFilter = action.filter
                    Page.SEARCH -> {
                        searchFilter = action.filter
                        return changeSearch()
                    }
                    else -> return
                }
                mutable.update { it.copy(filter = action.filter).forNewCriteria() }
                load()
            }
            is Action.Order -> {
                // A different order is still the same collection. Never splice
                // old rows into it. Carry only physically bound selections.
                val held = if (ui.picking) emptyList() else ui.chosenRows().filter { it.identity.isNotBlank() }
                sortModes[ui.page] = action.sort
                mutable.update {
                    it.copy(sort = action.sort).forNewCriteria().copy(
                        selected = held.mapTo(linkedSetOf()) { item -> item.path }, offPage = held
                    )
                }
                load(quiet = held.isNotEmpty())
                if (_overlay.value.dual) loadOther(replace = true)
            }
            is Action.RecordSearch -> {
                preferences.recordSearch = action.enabled
                historyRevision++
                // Pause suggestions and future writes. Only the independent clear action
                // with its own confirmation is allowed to erase existing history.
                mutable.update { it.copy(recordSearch = action.enabled, history = emptyList()) }
            }
            is Action.Theme -> {
                preferences.theme = action.mode
                mutable.update { it.copy(theme = action.mode) }
            }
            is Action.Density -> {
                preferences.density = action.density
                mutable.update { it.copy(density = action.density) }
            }
            is Action.Ignore -> {
                preferences.ignored = action.rules
                mutable.update { it.copy(ignored = preferences.ignored) }
                sync.refresh()
            }
            Action.ToggleGrid -> {
                preferences.grid = !ui.grid
                mutable.update { it.copy(grid = preferences.grid) }
            }
            Action.ToggleHidden -> {
                preferences.hidden = !ui.showHidden
                if (ui.page == Page.SEARCH) return changeSearch(hidden = preferences.hidden)
                mutable.update { it.copy(showHidden = preferences.hidden).forNewCriteria() }
                load()
                if (_overlay.value.dual) loadOther(replace = true)
            }
            is Action.SelectAll -> selectAll(action.invert)
            Action.CancelSelectionLoad -> stopSelection()
            is Action.Select -> {
                val tapped = action.tapped
                if (tapped != null && listOf(tapped).conflictWith(ui.items) != null)
                    return tell("原文件已被替换或修改，请重新选择")
                val available = ui.items.filter { allowed(it, ui.picking) }.mapTo(hashSetOf()) { it.path }
                val held = ui.offPage.filterTo(mutableListOf()) { it.path in action.paths }
                if (!ui.picking && tapped != null && tapped.identity.isNotBlank() &&
                    tapped.path in action.paths && tapped.path !in available && allowed(tapped, false) &&
                    !tapped.incompatible && held.none { it.path == tapped.path }) held.add(tapped)
                held.mapTo(available) { it.path }
                val selected = action.paths.intersect(available)
                if (!ui.picking && selected.size != action.paths.size)
                    return tell("无法确认所选项目，已保留原选择")
                if (ui.picking && selected.size > MAX_ATTACHMENTS)
                    tell("一次最多选择 $MAX_ATTACHMENTS 个附件，已保留原选择")
                else if (selected.size > MAX_SELECTED) tell("一次最多选择 $MAX_SELECTED 项，请缩小范围")
                else if (!ui.picking || ui.canPickMany || selected.size <= 1) {
                    mutable.update { it.copy(selected = selected, offPage = held) }
                }
            }
            Action.ClearHistory -> io(Dispatchers.Main.immediate) {
                historyGate.withLock {
                    index.clearHistory()
                    historyRevision++
                    mutable.update { it.copy(history = emptyList()) }
                }
            }
            Action.Submit -> remember()
            Action.More -> load(more = true)
            Action.Refresh -> {
                when {
                    // File-page refresh never requests a foreground/whole-volume
                    // scan. Lost roots are recovered by the normal grant/mount loop.
                    ui.page == Page.FILES -> {
                        if (roots.isNotEmpty()) {
                            // Keep the loaded native window and independently
                            // repair index metadata for just this directory.
                            sync.refreshDirectories(setOf(File(ui.path)))
                            reloadCurrent(manual = true)
                        }
                        return
                    }
                    roots.isEmpty() -> sync.foreground(true)
                    ui.page == Page.HOME || ui.page == Page.SEARCH -> sync.checkRecentChanges()
                    ui.page == Page.SETTINGS || ui.page == Page.STORAGE -> sync.refresh()
                }
                load(quiet = ui.selected.isNotEmpty() && !ui.picking, forceLive = true)
            }
            Action.Rebuild -> sync.refresh(true)
            Action.CancelScan -> sync.cancel()
            is Action.CancelJob -> tasks.cancel(action.ticketId)
            is Action.Retry -> tasks.retryLast(action.ticketId)
            Action.AddTab -> browse(ui.path, true)
            is Action.Tab -> {
                val current = ui
                if (current.page != Page.FILES || current.picking || action.index !in current.tabs.indices) return
                if (!action.close) {
                    if (action.index != current.tab || current.error != null) openPage(Page.FILES, tab = action.index)
                    return
                }
                if (current.tabs.size <= 1) return
                val next = current.tabs.filterIndexed { index, _ -> index != action.index }
                val ids = current.tabIds.filterIndexed { index, _ -> index != action.index }
                if (action.index == current.tab) {
                    saveTabs(next, current.tab.coerceAtMost(next.lastIndex), tabIds = ids)
                } else {
                    // A background close only changes the strip. Keep the current page, cursor and in-flight read.
                    val active = if (action.index < current.tab) current.tab - 1 else current.tab
                    preferences.tabs = next
                    mutable.update { it.copy(tabs = next, tab = active, tabIds = ids) }
                }
            }
            is Action.Create -> if (!ui.picking) {
                val target = action.target
                if (!ui.directoryAvailable || target == null || target.path != ui.path || target != ui.directoryTarget)
                    return tell("无法确认目标文件夹，请重新选择")
                submit(Command.Create(File(target.path), action.name, action.directory, displayedTarget = target))
            }
            is Action.Import -> requestImport(action.target)
            is Action.ClearClipboard -> clearClipboard(action.clipboardRevision)
            is Action.Paste -> if (ui.clipboard > 0) {
                when {
                    !ui.directoryAvailable || ui.selected.isNotEmpty() ||
                        !action.matchesDestination(ui.path, ui.directoryTarget) || !action.matchesClipboard(ui) ->
                        tell("目标或待处理文件已变化，请重新确认")
                    ui.job != null -> tell("已有任务正在进行，请稍后重试")
                    else -> paste(action)
                }
            }
            is Action.Do -> perform(action)
            Action.FinishPicking -> {
                val entries = ui.items.filter { it.path in ui.selected }
                if (ui.picking && entries.isNotEmpty() && entries.size == ui.selected.size &&
                    (ui.canPickMany || entries.size == 1) &&
                    entries.all { allowed(it, true) }) {
                    transfer(entries, Event.Kind.PICK)
                }
            }
        }
    }

    private fun back() {
        when {
            ui.selecting -> stopSelection()
            _overlay.value.result != null -> dismissResult()
            _overlay.value.tasks -> closeTasks()
            ui.selected.isNotEmpty() -> mutable.update { it.copy(selected = emptySet(), offPage = emptyList()) }
            _overlay.value.dual -> closeDual()
            ui.page == Page.FILES && ui.path.isNotEmpty() && ui.path !in ui.roots -> {
                val parent = File(ui.path).parent
                val folder = ui.path
                if (parent != null && ui.roots.keys.any { Boundaries.within(parent, it) }) {
                    browse(parent, focus = folder)
                } else openPage(Page.HOME)
            }
            ui.page in setOf(Page.SETTINGS, Page.FAVORITES, Page.RECENT, Page.TRASH, Page.DUPLICATES) ->
                openPage(origin.takeIf { it != ui.page } ?: Page.HOME)
            ui.page == Page.SEARCH && origin == Page.FILES -> openPage(Page.FILES)
            ui.page != Page.HOME -> openPage(Page.HOME)
            else -> out.trySend(Event.Finish)
        }
    }

    private fun io(dispatcher: CoroutineDispatcher = Dispatchers.IO, block: suspend () -> Unit): Job {
        return viewModelScope.launch(dispatcher) {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (_: SecurityException) {
                tell("当前授权不可用，请检查文件访问权限")
            } catch (error: java.io.IOException) {
                tell(tasks.errorText(error))
            } catch (error: android.system.ErrnoException) {
                tell(tasks.errorText(error))
            } catch (_: Exception) {
                tell("文件已变化或不可访问，请刷新后重试")
            }
        }
    }

    private fun remember() {
        val q = ui.query.trim()
        val session = permissionSession
        if (!ui.recordSearch || ui.picking || ui.page != Page.SEARCH || q.isEmpty()) return
        // Queue writes and clears in user-action order. FileIndex dispatches the SQL to IO.
        io(Dispatchers.Main.immediate) {
            historyGate.withLock {
                if (!ui.recordSearch || !preferences.recordSearch || permissionSession != session || !canDeliverRead()) return@withLock
                index.remember(q)
                val fresh = index.history()
                if (!ui.recordSearch || !preferences.recordSearch || permissionSession != session || !canDeliverRead()) return@withLock
                historyRevision++
                mutable.update { it.copy(history = fresh) }
            }
        }
    }

    private fun discardClipboard(submitted: Boolean = false) {
        // A submitted job still needs the deferred source proof.
        if (!submitted) clipboardProof?.cancel()
        clipboard = emptyList()
        clipboardProof = null
    }

    private fun clearClipboard(revision: Long, submitted: Boolean = false) {
        if (revision == 0L || revision != ui.clipboardRevision) return
        discardClipboard(submitted)
        mutable.update { it.copy(clipboard = 0, cut = false, clipboardRevision = 0L) }
    }

    internal fun proposeAlternatePaste(request: Action.Paste): AlternatePaste? {
        if (applyGrantChange() || !Volumes.granted(app)) return null
        val proposal = AlternatePaste(request, clipboard, permissionSession)
        if (proposal.matches(ui, _overlay.value, clipboard, permissionSession)) return proposal
        if (ui.clipboard > 0) tell("目标或待处理文件已变化，请重新确认")
        return null
    }

    internal fun pasteToAlternate(proposal: AlternatePaste) {
        if (applyGrantChange()) return
        if (proposal.matches(ui, _overlay.value, clipboard, permissionSession)) paste(proposal.request)
        else tell("目标或待处理文件已变化，请重新确认")
    }

    private fun paste(action: Action.Paste) {
        if (ui.picking || clipboard.size != action.count || !ui.granted) return
        val target = action.target ?: return tell("无法确认目标文件夹，请重新选择")
        if (ui.roots.keys.none { Boundaries.within(action.path, it) }) {
            tell("请先选定目标文件夹")
            return
        }
        val request = Command.Files(if (action.cut) Op.CUT else Op.COPY, clipboard,
            destination = File(action.path), selection = clipboardProof, displayedTarget = target)
        if (submit(request)) clearClipboard(action.clipboardRevision, submitted = true)
    }

    private fun submit(command: Command): Boolean {
        if (applyGrantChange() || ui.picking || !ui.granted || !Volumes.granted(app)) return false
        if (!tasks.submit(command)) {
            tell("当前任务较多，请稍后重试")
            return false
        }
        mutable.update { it.copy(selected = emptySet(), offPage = emptyList()) }
        return true
    }

    private fun perform(action: Action.Do) {
        val entries = action.entries.distinctBy { it.path }
        val first = entries.firstOrNull() ?: return
        val op = action.op
        if (entries.size != action.entries.size) return tell("选择中有重复目标，请重新选择")
        // Never substitute a same-path row for the user's immutable selection.
        // A late callback can race with a positive replacement / pending event.
        val conflict = entries.conflictWith(ui.items)
        if (conflict != null) {
            tell(when {
                conflict.pending -> "文件仍在写入，请完成后再试"
                ui.page == Page.TRASH -> "回收记录已变化，请重新选择"
                else -> "文件已被替换或修改，请重新选择"
            })
            return
        }
        // A content read can use a fallback key captured before the menu opened.
        // Never learn a replacement's key on tap or use a read proof for deletion.
        if (entries.any { row -> row.readKey?.search?.let { ui.page != Page.SEARCH || ui.query != it } == true }) {
            return tell("搜索内容已切换，请重新选择")
        }
        if (entries.any { it.identity.isBlank() &&
                (op in setOf(Op.TRASH, Op.CUT, Op.RENAME, Op.BATCH_RENAME) ||
                    it.readKey == null && op !in setOf(Op.LOCATE, Op.COPY_PATH, Op.FAVORITE, Op.NEW_TAB))
            }) {
            tell("暂时无法确认文件身份，请在文件页重新选择")
            return
        }
        if (ui.picking && op != Op.LOCATE) return
        if (ui.page == Page.TRASH && op !in setOf(Op.RESTORE, Op.PURGE)) return
        if (ui.page != Page.TRASH && op in setOf(Op.RESTORE, Op.PURGE)) return
        if (op == Op.PURGE && !entries.mayPurge()) {
            tell("部分文件没有可核验的回收记录，请先还原")
            return
        }
        if (entries.any { it.incompatible } || entries.any { it.pending } &&
            (ui.picking || op != Op.LOCATE || entries.size != 1 || !ui.hasCurrentRows(entries))) {
            tell("文件仍在写入或不可用，请完成后再试")
            return
        }
        remember()
        when (op) {
            Op.OPEN, Op.PREVIEW, Op.OPEN_WITH -> when {
                first.dir -> browse(first.path)
                op != Op.OPEN_WITH && first.canPreview() -> {
                    if (first.identity.isBlank()) return tell("无法确认预览目标，请在文件页重新选择")
                    val volumes = roots.toList()
                    val session = permissionSession
                    val generation = grantGeneration
                    io {
                        app.readiness.requireReady(Browser.verified(first, volumes), volumes)
                        if (session == permissionSession && generation == grants.generation.value &&
                            Volumes.granted(app)) {
                            preferences.recent = listOf(first.path) + preferences.recent
                            val volume = volumes.single { Boundaries.within(first.path, it.root) }
                            out.send(Event.Preview(first.path, session, first, generation, volume.mediaName))
                        }
                    }
                }
                else -> transfer(listOf(first), Event.Kind.OPEN)
            }
            Op.LOCATE -> File(first.path).parent?.let { browse(it, focus = first.path) }
            Op.COPY_PATH -> out.trySend(Event.Path(first.path, permissionSession))
            Op.SHARE -> transfer(entries, Event.Kind.SHARE)
            Op.FAVORITE -> {
                val paths = entries.map { it.path }.toSet()
                val next = if (ui.favorites.containsAll(paths)) ui.favorites - paths
                    else (ui.favorites + paths).distinct()
                preferences.favorites = next
                mutable.update { it.copy(favorites = next, selected = emptySet(), offPage = emptyList()) }
                if (ui.page == Page.FAVORITES) load()
            }
            Op.COPY, Op.CUT -> {
                clipboardProof?.cancel()
                val volumes = roots.toList()
                clipboardProof = if (entries.any { it.identity.isBlank() }) viewModelScope.async(Dispatchers.IO) {
                    MutationScope.capture(Command.Files(op, entries), volumes)
                } else null
                clipboard = entries
                val revision = ++nextClipboardRevision
                mutable.update {
                    it.copy(clipboard = entries.size, cut = op == Op.CUT, clipboardRevision = revision,
                        selected = emptySet(), offPage = emptyList())
                }
                if (ui.page !in setOf(Page.HOME, Page.FILES, Page.SEARCH)) openPage(Page.FILES)
            }
            Op.NEW_TAB -> {
                val folder = if (first.dir) first.path else File(first.path).parent ?: return
                browse(folder, newTab = true, focus = first.path.takeUnless { first.dir })
            }
            else -> submit(Command.Files(op, entries, action.name))
        }
    }

    private fun transfer(entries: List<Entry>, kind: Event.Kind) {
        if (entries.any { it.dir || it.pending || it.incompatible } || entries.isEmpty()) {
            tell("只能分享已完成的文件，请先将文件夹压缩为 ZIP")
            return
        }
        if (entries.size > MAX_ATTACHMENTS) {
            tell("所选文件较多，请分批发送或先压缩")
            return
        }
        val volumes = roots.toList()
        val session = permissionSession
        val generation = grantGeneration
        val picking = kind == Event.Kind.PICK
        if (picking) mutable.update { it.copy(pickerBusy = true) }
        val job = io {
            var queued = false
            try {
                val uris = attachmentUris(app, entries, volumes) {
                    if (generation != grants.generation.value || session != permissionSession ||
                        !Volumes.granted(app)) throw SecurityException()
                }
                val types = entries.map { FileFacts.mime(it.name) }.distinct()
                if (kind == Event.Kind.OPEN) preferences.recent = listOf(entries.first().path) + preferences.recent
                val proof = if (picking) entries.toList() else emptyList()
                out.send(Event.Transfer(uris, AttachmentTypes.common(types), kind, session, proof, types))
                queued = true
            } finally {
                // A buffered result keeps the button disabled until mayDeliver rechecks its session.
                if (picking && !queued) mutable.update {
                    if (it.accessSession == session) it.copy(pickerBusy = false) else it
                }
            }
        }
        if (picking) pickerJob = job
    }

    internal fun closeTasks() = _overlay.update { it.copy(tasks = false) }
    internal fun dismissResult(expected: OpResult? = _overlay.value.result): Boolean {
        if (expected == null || _overlay.value.result !== expected) return false
        _overlay.update { it.copy(result = null) }
        return true
    }

    internal fun showResult(result: OpResult) {
        if (applyGrantChange() || !ui.granted || ui.picking || !Volumes.granted(app)) return
        if (!dismissResult(result)) return
        if (result.recover.isNotEmpty()) {
            submit(Command.Files(Op.RESTORE, result.recover))
        } else result.location?.let { file ->
            val target = file.parent ?: return@let
            browse(target, focus = file.path)
        }
    }

    private fun toggleDual() {
        if (_overlay.value.dual) {
            closeDual()
            return
        }
        if (ui.page != Page.FILES) openPage(Page.FILES)
        val neighbor = ui.tabs.getOrNull(if (ui.tab > 0) ui.tab - 1 else ui.tab + 1)
        val root = ui.roots.keys.firstOrNull() ?: return
        val alternate = _overlay.value.alternate.takeIf { p -> ui.roots.keys.any { Boundaries.within(p, it) } }
        _overlay.update {
            it.copy(dual = true, alternate = alternate ?: neighbor ?: root,
                directoryTarget = null, neighbors = emptyList(), nextPage = false, loading = true, error = null)
        }
        updateWatchedFolders()
        loadOther()
    }

    internal fun closeDual() {
        sideRequest++
        sideJob?.cancel()
        _overlay.update {
            it.copy(dual = false, directoryTarget = null, neighbors = emptyList(), nextPage = false, error = null, loading = false)
        }
        updateWatchedFolders()
    }

    internal fun navigateOther(path: String) {
        if (applyGrantChange() || !ui.granted || ui.picking || !Volumes.granted(app)) return
        if (!_overlay.value.dual || ui.roots.keys.none { Boundaries.within(path, it) }) return
        _overlay.update {
            it.copy(alternate = path, directoryTarget = null, neighbors = emptyList(), nextPage = false, loading = true, error = null)
        }
        updateWatchedFolders()
        loadOther()
    }

    internal fun swap() {
        if (applyGrantChange() || !ui.granted || ui.picking || !Volumes.granted(app)) return
        if (!_overlay.value.dual) return
        val path = ui.path
        browse(_overlay.value.alternate)
        navigateOther(path)
    }

    internal fun loadOther(more: Boolean = false, replace: Boolean = false) {
        if (!ui.granted || ui.picking || !canDeliverRead()) return
        val current = _overlay.value
        if (!current.dual || (more && (!current.nextPage || current.loading))) return
        val priorPages = (current.neighbors.size.coerceIn(1, MAX_SELECTED) - 1) / PAGE_SIZE + 1
        val volumes = roots.toList()
        val snapshot = ui
        val session = permissionSession
        val token = ++sideRequest
        fun currentRead(): Boolean = token == sideRequest && session == permissionSession &&
            _overlay.value.dual && _overlay.value.alternate == current.alternate && ui.granted &&
            roots == volumes && ui.sort == snapshot.sort && ui.showHidden == snapshot.showHidden && canDeliverRead()
        sideJob?.cancel()
        _overlay.update {
            if (replace || it.error != null) {
                it.copy(neighbors = emptyList(), nextPage = false, loading = true, error = null)
            } else it.copy(loading = true, error = null)
        }
        // A fast page may finish before Main.immediate assigns sideJob. Queue the
        // read after publishing the new path, sort order or visibility setting.
        sideJob = viewModelScope.launch(Dispatchers.Main) {
            try {
                val result = withContext(Dispatchers.IO) {
                    suspend fun page(): Slice {
                        if (!isActive) throw CancellationException()
                        if (!Volumes.granted(app)) throw SecurityException()
                        val append = more && current.neighbors.size + PAGE_SIZE >= MAX_SELECTED
                        // Ordinary paging replaces one live ordered prefix, even
                        // before the corresponding index revision is published.
                        val limit = if (append || replace) PAGE_SIZE else
                            (priorPages * PAGE_SIZE + if (more) PAGE_SIZE else 0).coerceAtMost(MAX_SELECTED - 1)
                        var target: DirectoryTarget? = null
                        if (append) {
                            val rows = nativePage(File(current.alternate), volumes, snapshot.sort,
                                snapshot.showHidden, limit + 2, current.neighbors.size - 1) { target = it }
                            if (target == current.directoryTarget &&
                                rows.firstOrNull()?.sameNativeAnchor(current.neighbors.lastOrNull()) == true) {
                                return Slice(rows.drop(1).take(limit), more = rows.size > limit + 1,
                                    appended = true, directoryTarget = target)
                            }
                        }
                        val prefix = if (append) MAX_SELECTED - 1 else limit
                        val rows = nativePage(File(current.alternate), volumes, snapshot.sort,
                            snapshot.showHidden, prefix + 1, 0) { target = it }
                        return Slice(rows.take(prefix), more = rows.size > prefix, directoryTarget = target)
                    }
                    page()
                }
                if (!currentRead()) return@launch
                val old = if (result.appended) current.neighbors else emptyList()
                val combined = (old + result.rows).distinctBy { it.path }
                _overlay.update {
                    it.copy(loading = false, neighbors = combined, directoryTarget = result.directoryTarget,
                        nextPage = result.more)
                }
            } catch (e: CancellationException) {
                // A replaced index generation can interrupt an otherwise live job.
                // User navigation and close cancel the job itself and own the next state.
                if (isActive && currentRead()) _overlay.update {
                    it.copy(loading = false, directoryTarget = null, neighbors = emptyList(), nextPage = false,
                        error = "存储设备已变化，请重试。")
                }
                throw e
            } catch (_: Exception) {
                if (currentRead()) _overlay.update {
                    it.copy(loading = false, directoryTarget = null, neighbors = emptyList(), nextPage = false,
                        error = "无法打开此文件夹")
                }
            }
        }
    }
}
