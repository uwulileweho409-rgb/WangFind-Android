package com.wangfind.android

import android.net.Uri
import android.os.StatFs
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.wangfind.android.jobs.AlternatePaste
import com.wangfind.android.jobs.Command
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock

private const val PAGE_SIZE = 72

internal data class Overlay(
    val tasks: Boolean = false,
    val dual: Boolean = false,
    val result: OpResult? = null,
    val alternate: String = "",
    val neighbors: List<Entry> = emptyList(),
    val nextPage: Boolean = false,
    val loading: Boolean = false,
    val error: String? = null
)

/** UI state is in memory across rotations. Public document IDs never become filesystem input. */
class MainModel(application: android.app.Application) : AndroidViewModel(application) {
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
    private var selectJob: Job? = null
    private var sideJob: Job? = null
    private var sideRequest = 0L
    private var sideRevision: Long? = null
    @Volatile private var permissionSession = 0L
    private var clipboard: List<Entry> = emptyList()
    private var clipboardProof: Deferred<MutationScope>? = null
    private var filters = emptyList<String>()
    private var origin = Page.HOME
    private var homeFilter = Filter()
    private var searchFilter = Filter()
    private val sortModes = mutableMapOf(Page.FILES to Sort.NAME)
    private var pendingImport: PendingImport? = null
    private var importSetup: Job? = null
    private var boundVolumes: List<Volume> = emptyList()
    private var configured = false
    private var visible = false
    private val grants = app.storageGrants
    private var grantGeneration = grants.generation.value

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
                importSetup?.cancel()
                pendingImport = null
                stopSelection()
                if (boundVolumes.isNotEmpty() && boundVolumes != volumes) {
                    sideJob?.cancel()
                    _overlay.value = Overlay()
                    clipboard = emptyList()
                    clipboardProof = null
                    mutable.update { it.copy(clipboard = 0, cut = false, history = emptyList(), usage = Usage()) }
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
                        granted = true, roots = paths, path = tabs[tab], tabs = tabs, tab = tab, tabIds = tabIds,
                        theme = preferences.theme, density = preferences.density, grid = preferences.grid,
                        showHidden = preferences.hidden, ignored = preferences.ignored, recordSearch = preferences.recordSearch,
                        favorites = preferences.favorites, items = emptyList(), selected = emptySet(), error = null
                    )
                }
                load()
            }
        }
        viewModelScope.launch { sync.progress.collect { p -> mutable.update { if (it.granted) it.copy(scan = p) else it } } }
        viewModelScope.launch {
            sync.revision.collectLatest { revision ->
                if (ui.granted && roots.isNotEmpty()) {
                    val session = permissionSession
                    delay(90)
                    if (ui.page.tracksListing()) {
                        refreshListing(ui.page, revision, session)
                    } else if (ui.selected.isEmpty() && !ui.selecting && ui.page !in listOf(Page.SETTINGS, Page.DUPLICATES)) {
                        load(quiet = true)
                        if (_overlay.value.dual) loadOther()
                    }
                }
            }
        }
        viewModelScope.launch { sync.messages.collect { tell(it) } }
        viewModelScope.launch { tasks.progress.collect { p -> mutable.update { if (it.granted && !it.picking) it.copy(job = p) else it } } }
        viewModelScope.launch { tasks.retry.collect { r -> mutable.update { if (it.granted && !it.picking) it.copy(retry = r != null) else it } } }
        viewModelScope.launch {
            tasks.results.collect { result ->
                if (!ui.granted || ui.picking || !Volumes.granted(app)) return@collect
                // submit() already retired its own selection. A late result may belong
                // to another window or precede a newer selection, search, or append.
                mutable.update { it.copy(favorites = preferences.favorites) }
                val updated = preferences.tabs.takeIf {
                    result.size == null && it.isNotEmpty() && it.size == ui.tabs.size && it != ui.tabs
                }
                if (updated != null && ui.page == Page.FILES && updated[ui.tab] != ui.path) {
                    openPage(Page.FILES, tabs = updated, forceLive = true)
                } else {
                    if (updated != null) mutable.update { it.copy(tabs = updated, path = updated[it.tab]) }
                    // A mutation also emits a revision. The collector will replay it after
                    // the in-flight request or selection completes.
                    if (result.size == null && (!ui.page.tracksListing() ||
                            ui.selected.isEmpty() && !ui.selecting && listing?.isActive != true)) {
                        load(quiet = true, forceLive = true)
                    }
                }
                if (result.failed || result.recover.isNotEmpty() || result.size != null || result.location != null) {
                    _overlay.update { it.copy(result = result) }
                } else tell(result.message)
                if (result.size == null && _overlay.value.dual && sideJob?.isActive != true) loadOther()
            }
        }
    }

    fun configure(pick: Boolean, multiple: Boolean, types: List<String>) {
        if (configured) return
        configured = true
        filters = types.filter { it.contains('/') }.take(32)
        mutable.update {
            it.copy(picking = pick, canPickMany = pick && multiple, job = if (pick) null else it.job,
                retry = !pick && it.retry)
        }
    }

    private fun clearStorageState(stillGranted: Boolean, retireQueue: Boolean = true) {
        if (!stillGranted) app.maintenance.update(false)
        permissionSession++
        request++
        boundVolumes = emptyList()
        importSetup?.cancel()
        if (retireQueue) tasks.invalidateAccess()
        listing?.cancel()
        sideJob?.cancel()
        stopSelection()
        nextOffset = 0
        clipboard = emptyList()
        clipboardProof = null
        pendingImport = null
        origin = Page.HOME
        homeFilter = Filter()
        searchFilter = Filter()
        searchCadence.reset()
        listingRevision = null
        _overlay.value = Overlay()
        mutable.value = ui.withoutAccess().copy(
            granted = stillGranted, theme = preferences.theme, density = preferences.density,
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
        if (applyGrantChange()) return false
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

    private fun requestImport() {
        if (ui.picking || !ui.directoryAvailable || !Volumes.granted(app)) return
        if (pendingImport != null || importSetup?.isActive == true) return
        val folder = File(ui.path)
        val session = permissionSession
        importSetup = viewModelScope.launch {
            try {
                val guard = withContext(Dispatchers.IO) {
                    MutationScope.captureDirectory(folder, Volumes.list(app))
                }
                if (session != permissionSession || ui.path != folder.path || ui.picking ||
                    ui.page != Page.FILES || !ui.directoryAvailable || !Volumes.granted(app)) return@launch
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
        sync.foreground(visible)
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

    private data class Slice(
        val rows: List<Entry> = emptyList(),
        val history: List<String>? = null,
        val usage: Usage? = null,
        val more: Boolean = false,
        val hints: Map<String, MatchHints> = emptyMap(),
        val listingRevision: Long? = null
    )

    private fun Page.tracksListing() = this == Page.HOME || this == Page.FILES || this == Page.SEARCH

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
                    if (_overlay.value.dual && sideJob?.isActive != true) loadOther()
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
        listingRevision = null
        nextOffset = 0
        mutable.update {
            it.copy(items = emptyList(), selected = emptySet(), hints = emptyMap(), history = emptyList(),
                usage = Usage(), loading = false, more = false, error = "存储设备已变化，请刷新后重试。")
        }
    }

    private fun load(
        more: Boolean = false, typing: Boolean = false, quiet: Boolean = false, forceLive: Boolean = false
    ) {
        val snapshot = ui
        if (snapshot.selecting && (more || quiet)) return
        if (snapshot.selecting) stopSelection()
        if (!snapshot.granted || roots.isEmpty() || (more && (snapshot.loading || !snapshot.more))) return
        if (more && snapshot.page.tracksListing() && listingRevision != sync.revision.value) {
            // Offset belongs to the old ordering. The revision collector reloads page one
            // when the selection is cleared, without replacing the user's selection.
            if (snapshot.selected.isNotEmpty()) tell("列表已变化，结束选择后将自动更新")
            return
        }
        listing?.cancel()
        val token = ++request
        val offset = if (more) nextOffset else 0
        // Refresh the loaded home/directory window in one ordered read. Reserve one
        // row for the next-page check within the 2,000-row index and browser limits.
        val pageSize = if (quiet && (snapshot.page == Page.HOME || snapshot.page == Page.FILES)) {
            nextOffset.coerceIn(PAGE_SIZE, MAX_SELECTED - 1)
        } else PAGE_SIZE
        val historySnapshot = historyRevision
        val volumes = roots.toList()
        val inherited = if (more) snapshot.items else emptyList()
        val keep = more || quiet
        val wait = if (typing) searchCadence.waitMillis(snapshot.query, SystemClock.uptimeMillis()) else 0L
        mutable.update {
            it.copy(
                // Keep a paged list marked as such until its replacement arrives.
                // Otherwise the selection header offers a single-page "select all".
                loading = !quiet || it.items.isEmpty() || it.more, error = null,
                items = if (keep) it.items else emptyList(),
                hints = if (keep) it.hints else emptyMap(),
                selected = if (keep) it.selected else emptySet(),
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
                    read(snapshot, volumes, offset, forceLive, pageSize)
                }
                if (token != request || !canDeliverRead()) return@launch
                if (!more) listingRevision = result.listingRevision
                nextOffset = offset + pageSize
                val rows = (inherited + result.rows).distinctBy { it.path }
                mutable.update {
                    it.copy(
                        items = rows, selected = it.retainedSelection(rows),
                        hints = if (more) it.hints + result.hints else result.hints,
                        history = if (!it.recordSearch || !preferences.recordSearch) emptyList()
                            else result.history?.takeIf { historySnapshot == historyRevision } ?: it.history,
                        usage = result.usage ?: it.usage,
                        more = result.more && (!more || inherited.size < rows.size), loading = false, error = null
                    )
                }
            } catch (e: CancellationException) {
                if (isActive) interruptedListing(token)
                throw e
            } catch (_: Exception) {
                if (request == token && canDeliverRead()) {
                    val text = when (snapshot.page) {
                        Page.FILES -> "目录不可访问或已移动，请返回上一级。"
                        Page.DUPLICATES -> "无法继续比较文件，请检查授权及存储状态。"
                        else -> "暂时无法读取，请检查存储授权或刷新索引。"
                    }
                    mutable.update { it.copy(loading = false, error = text) }
                }
            }
        }
    }

    private suspend fun read(
        s: UiState, volumes: List<Volume>, offset: Int, forceLive: Boolean, pageSize: Int = PAGE_SIZE
    ): Slice {
        if (!Volumes.granted(app)) throw SecurityException()
        // Sample on the worker after input coalescing. An append cannot vouch for earlier pages.
        val revision = if (s.page.tracksListing() && offset == 0) sync.revision.value else null
        val filter = if (s.filter.label in dateOptions) s.filter.period(s.filter.label) else s.filter
        val filtering = s.picking && filters.isNotEmpty() && "*/*" !in filters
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
            Page.FILES -> browser.page(
                File(s.path), volumes, s.sort, s.showHidden, pageSize + 1, offset,
                forceLive
            )
            Page.RECENT -> browser.saved(
                preferences.recent, volumes, s.showHidden, pageSize + 1, offset
            )
            Page.FAVORITES -> browser.saved(
                preferences.favorites, volumes, s.showHidden, pageSize + 1, offset,
                // The default is the user's saved order, independent of file timestamps.
                sort = s.sort.takeUnless { it == Sort.NEWEST }
            )
            Page.TRASH -> if (s.picking) emptyList() else {
                val ops = FileOps(volumes.map { it.dir }, File(app.filesDir, "recovery"))
                ops.listTrash().drop(offset).take(pageSize + 1).map(Browser::trash)
            }
            Page.DUPLICATES -> return Slice(duplicates(index, volumes))
            Page.STORAGE -> {
                val stats = index.stats()
                val folders = index.largestFolders(30)
                val storage = volumes.mapNotNull { runCatching { StatFs(it.root) }.getOrNull() }
                return Slice(usage = Usage(storage.sumOf { it.totalBytes }, storage.sumOf { it.availableBytes },
                    stats.count, stats.kinds, folders.map { it.path to it.bytes }))
            }
            Page.SETTINGS -> return Slice()
        }
        val rows = list.take(pageSize).toMutableList()
        val focus = s.focusedPath
        if (s.page == Page.FILES && offset == 0 && focus != null && rows.none { it.path == focus } &&
            File(focus).parent == s.path && (s.showHidden || !File(focus).name.startsWith("."))) {
            browser.saved(listOf(focus), volumes).singleOrNull()?.let { rows.add(0, it) }
        }
        val hints = if (s.page == Page.SEARCH && s.query.isNotBlank()) index.matchHints(s.query, rows) else emptyMap()
        // Keep folders navigable and show other file types as unavailable in picker mode.
        val shown = if (!filtering) rows else rows.map {
            if (it.dir || it.pending || accepts(it.mime)) it else it.copy(pending = true, incompatible = true)
        }
        return Slice(shown, more = list.size > pageSize, hints = hints, listingRevision = revision)
    }

    private fun accepts(mime: String) = filters.isEmpty() || filters.any {
        it == "*/*" || it.equals(mime, true) || it.endsWith("/*") && it.substringBefore('/').equals(mime.substringBefore('/'), true)
    }

    private fun saveTabs(
        tabs: List<String>, tab: Int, focus: String? = null, tabIds: List<Int> = ui.tabIds
    ) {
        if (tabs.isEmpty() || tab !in tabs.indices) return
        preferences.tabs = tabs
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
        if (ui.picking && page in setOf(Page.TRASH, Page.SETTINGS, Page.DUPLICATES)) {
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
                tabs = tabs, tab = tab, tabIds = tabIds, path = tabs.getOrNull(tab) ?: it.path,
                selected = emptySet(), items = emptyList(), hints = emptyMap(), more = false,
                loading = true, error = null)
        }
        sync.currentFolder(if (page == Page.FILES) File(ui.path) else null)
        load(forceLive = forceLive)
    }

    private fun stopSelection() {
        selectJob?.cancel()
        selectJob = null
        mutable.update { it.copy(selecting = false) }
    }

    private fun allowed(entry: Entry, picking: Boolean): Boolean =
        !entry.pending && (!picking || !entry.dir && accepts(entry.mime))

    private fun selectAll(invert: Boolean) {
        val current = ui
        if (current.selecting || current.picking && !current.canPickMany) return
        if (current.loading || listing?.isActive == true) return tell("列表正在更新，原选择未变，请稍后重试")
        if (current.error != null) return tell("读取未完成，原选择未变，请刷新后重试")
        val version = sync.revision.value
        if (current.page.tracksListing() && listingRevision != version) {
            return tell(if (current.selected.isNotEmpty()) "列表已变化，结束选择后将自动更新"
                else "列表已变化，请稍后重试")
        }
        val volumes = roots.toList()
        val next = nextOffset
        listing?.cancel()
        val token = ++request
        mutable.update { it.copy(selecting = true) }
        selectJob = viewModelScope.launch {
            val hints = current.hints.toMutableMap()
            var offset = next
            try {
                val (items, paths) = withContext(Dispatchers.IO) {
                    selectAcrossPages(current.selected, invert, current.items, current.more,
                        { allowed(it, current.picking) }) {
                        val slice = read(current.copy(focusedPath = null), volumes, offset, false)
                        offset += PAGE_SIZE
                        hints.putAll(slice.hints)
                        // The located row can be pinned before its own natural page.
                        val page = slice.rows.filterNot { it.path == current.focusedPath }
                        page to slice.more
                    }
                }
                if (token != request || !canDeliverRead()) return@launch
                if (version != sync.revision.value) throw SelectionChanged()
                nextOffset = offset
                mutable.update { it.copy(items = items, hints = hints, selected = paths, more = false) }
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
        items = emptyList(), hints = emptyMap(), selected = emptySet(), more = false,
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
        sync.currentFolder(null)
        load(typing = typing)
    }

    fun act(action: Action) {
        if (applyGrantChange() && action != Action.Back && action != Action.Grant) return
        if (ui.selecting && action != Action.Back && action != Action.CancelSelectionLoad) return
        if (action == Action.Back) return back()
        if (action == Action.Grant) {
            out.trySend(Event.Permission)
            return
        }
        if (!ui.granted) return
        when (action) {
            Action.Back, Action.Grant -> Unit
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
                sortModes[ui.page] = action.sort
                if (ui.page == Page.SEARCH) return changeSearch()
                mutable.update { it.copy(sort = action.sort).forNewCriteria() }
                load()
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
                val allowed = ui.items.filter { allowed(it, ui.picking) }.mapTo(hashSetOf()) { it.path }
                val selected = action.paths.intersect(allowed)
                if (selected.size > MAX_SELECTED) tell("一次最多选择 $MAX_SELECTED 项，请缩小范围")
                else if (!ui.picking || ui.canPickMany || selected.size <= 1) {
                    mutable.update { it.copy(selected = selected) }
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
                if (roots.isEmpty()) sync.foreground(true) else sync.refresh()
                load(forceLive = true)
            }
            Action.Rebuild -> sync.refresh(true)
            Action.CancelScan -> sync.cancel()
            Action.CancelJob -> tasks.cancel()
            Action.Retry -> tasks.retryLast()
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
            is Action.Create -> if (!ui.picking && ui.page == Page.FILES) {
                submit(Command.Create(File(ui.path), action.name, action.directory))
            }
            Action.Import -> if (ui.page == Page.FILES) requestImport()
            Action.ClearClipboard -> clearClipboard()
            Action.Paste -> if (ui.directoryAvailable && ui.job == null) paste(ui.path)
            is Action.Do -> perform(action)
            Action.FinishPicking -> {
                val entries = ui.items.filter { it.path in ui.selected }
                if (ui.picking && entries.isNotEmpty() && (ui.canPickMany || entries.size == 1) &&
                    entries.all { !it.dir && accepts(it.mime) && !it.pending }) {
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
            ui.selected.isNotEmpty() -> mutable.update { it.copy(selected = emptySet()) }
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

    private fun io(dispatcher: CoroutineDispatcher = Dispatchers.IO, block: suspend () -> Unit) {
        viewModelScope.launch(dispatcher) {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (_: SecurityException) {
                tell("当前授权不可用，请检查文件访问权限")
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

    private fun clearClipboard() {
        clipboard = emptyList()
        clipboardProof = null
        mutable.update { it.copy(clipboard = 0, cut = false) }
    }

    internal fun proposeAlternatePaste(path: String, cut: Boolean): AlternatePaste? {
        if (applyGrantChange() || !Volumes.granted(app)) return null
        val proposal = AlternatePaste(path, cut, clipboard, permissionSession)
        return proposal.takeIf { it.matches(ui, _overlay.value, clipboard, permissionSession) }
    }

    internal fun pasteToAlternate(proposal: AlternatePaste) {
        if (applyGrantChange()) return
        if (proposal.matches(ui, _overlay.value, clipboard, permissionSession)) paste(proposal.path)
        else tell("目标或待处理文件已变化，请重新确认")
    }

    private fun paste(path: String) {
        if (ui.picking || clipboard.isEmpty() || !ui.granted) return
        if (ui.roots.keys.none { Boundaries.within(path, it) }) {
            tell("请先选定目标文件夹")
            return
        }
        val request = Command.Files(if (ui.cut) Op.CUT else Op.COPY, clipboard,
            destination = File(path), selection = clipboardProof)
        if (submit(request)) clearClipboard()
    }

    private fun submit(command: Command): Boolean {
        if (applyGrantChange() || ui.picking || !ui.granted || !Volumes.granted(app)) return false
        if (!tasks.submit(command)) {
            tell("当前任务较多，请稍后重试")
            return false
        }
        mutable.update { it.copy(selected = emptySet()) }
        return true
    }

    private fun perform(action: Action.Do) {
        val entries = action.entries.distinctBy { it.path }
        val first = entries.firstOrNull() ?: return
        if (ui.page == Page.SEARCH && !ui.hasCurrentRows(entries)) {
            tell("搜索结果已变化，请重新选择")
            return
        }
        val op = action.op
        if (ui.picking && op != Op.LOCATE) return
        if (ui.page == Page.TRASH && op !in setOf(Op.RESTORE, Op.PURGE)) return
        if (ui.page != Page.TRASH && op in setOf(Op.RESTORE, Op.PURGE)) return
        if (op == Op.PURGE && !entries.mayPurge()) {
            tell("部分文件没有可核验的回收记录，请先还原")
            return
        }
        if (entries.any { it.incompatible } || entries.any { it.pending } &&
            (ui.picking || op != Op.LOCATE || entries.size != 1 || !ui.hasCurrentRows(entries))) {
            tell("文件状态待确认，请稍后刷新")
            return
        }
        remember()
        when (op) {
            Op.OPEN, Op.PREVIEW, Op.OPEN_WITH -> when {
                first.dir -> browse(first.path)
                op != Op.OPEN_WITH && first.canPreview() -> {
                    val volumes = roots.toList()
                    val session = permissionSession
                    io {
                        app.readiness.requireReady(Browser.verified(first, volumes), volumes)
                        if (session == permissionSession && Volumes.granted(app)) {
                            preferences.recent = listOf(first.path) + preferences.recent
                            out.send(Event.Preview(first.path, session))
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
                mutable.update { it.copy(favorites = next, selected = emptySet()) }
                if (ui.page == Page.FAVORITES) load()
            }
            Op.COPY, Op.CUT -> {
                clipboardProof?.cancel()
                val volumes = roots.toList()
                clipboardProof = if (entries.any { it.identity.isBlank() }) viewModelScope.async(Dispatchers.IO) {
                    MutationScope.capture(Command.Files(op, entries), volumes)
                } else null
                clipboard = entries
                mutable.update { it.copy(clipboard = entries.size, cut = op == Op.CUT, selected = emptySet()) }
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
        if (entries.any { it.dir || it.pending } || entries.isEmpty()) {
            tell("只能分享已完成的文件，请先将文件夹压缩为 ZIP")
            return
        }
        if (entries.size > 128 || entries.sumOf { it.path.length } > 40000) {
            tell("所选文件较多，请分批发送或先压缩")
            return
        }
        val volumes = roots.toList()
        val session = permissionSession
        val generation = grantGeneration
        io {
            fun requireAccess() {
                if (generation != grants.generation.value || session != permissionSession ||
                    !Volumes.granted(app)) throw SecurityException()
            }
            val uris = entries.map { entry ->
                requireAccess()
                ReadOnlyDocuments.uri(app, entry, volumes)
            }
            val mime = entries.map { it.mime }.distinct().singleOrNull()?.ifBlank { "*/*" } ?: "*/*"
            requireAccess()
            if (kind == Event.Kind.OPEN) preferences.recent = listOf(entries.first().path) + preferences.recent
            val proof = if (kind == Event.Kind.PICK) entries.toList() else emptyList()
            out.send(Event.Transfer(uris, mime, kind, session, proof))
        }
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
                neighbors = emptyList(), nextPage = false, loading = true, error = null)
        }
        loadOther()
    }

    internal fun closeDual() {
        sideRequest++
        sideRevision = null
        sideJob?.cancel()
        _overlay.update { it.copy(dual = false, neighbors = emptyList(), nextPage = false, error = null, loading = false) }
    }

    internal fun navigateOther(path: String) {
        if (applyGrantChange() || !ui.granted || ui.picking || !Volumes.granted(app)) return
        if (!_overlay.value.dual || ui.roots.keys.none { Boundaries.within(path, it) }) return
        _overlay.update {
            it.copy(alternate = path, neighbors = emptyList(), nextPage = false, loading = true, error = null)
        }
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
        val previous = sideRevision
        val priorPages = (current.neighbors.size.coerceIn(1, MAX_SELECTED) - 1) / PAGE_SIZE + 1
        val volumes = roots.toList()
        val snapshot = ui
        val session = permissionSession
        val token = ++sideRequest
        fun currentRead(): Boolean = token == sideRequest && session == permissionSession &&
            _overlay.value.dual && _overlay.value.alternate == current.alternate && ui.granted && canDeliverRead()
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
                        val version = sync.revision.value
                        val append = more && version == previous
                        // A primary selection can defer refresh. Never carry its old
                        // alternate offset into a new ordering. Re-read the prefix once.
                        val pages = if (append || replace) 1 else priorPages + if (more) 1 else 0
                        val limit = (pages * PAGE_SIZE).coerceAtMost(MAX_SELECTED - 1)
                        val rows = browser.page(File(current.alternate), volumes, snapshot.sort,
                            snapshot.showHidden, limit + 1, if (append) current.neighbors.size else 0)
                        return Slice(rows.take(limit), more = rows.size > limit, listingRevision = version)
                    }
                    val first = page()
                    if (first.listingRevision == sync.revision.value) first else page()
                }
                if (!currentRead()) return@launch
                val old = if (more && result.listingRevision == previous) current.neighbors else emptyList()
                sideRevision = result.listingRevision
                val combined = (old + result.rows).distinctBy { it.path }
                _overlay.update {
                    it.copy(loading = false, neighbors = combined,
                        nextPage = result.more && combined.size > old.size)
                }
            } catch (e: CancellationException) {
                // A replaced index generation can interrupt an otherwise live job.
                // User navigation and close cancel the job itself and own the next state.
                if (isActive && currentRead()) _overlay.update {
                    it.copy(loading = false, neighbors = emptyList(), nextPage = false, error = "存储设备已变化，请重试。")
                }
                throw e
            } catch (_: Exception) {
                if (currentRead()) _overlay.update {
                    it.copy(loading = false, neighbors = emptyList(), nextPage = false, error = "无法打开此文件夹")
                }
            }
        }
    }
}
