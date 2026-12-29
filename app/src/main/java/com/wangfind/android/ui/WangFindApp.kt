package com.wangfind.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ManageSearch
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.wangfind.android.chosenRows
import com.wangfind.android.model.Action
import com.wangfind.android.model.DirectoryTarget
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Filter
import com.wangfind.android.model.Op
import com.wangfind.android.model.Page
import com.wangfind.android.model.UiState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect

@Composable
fun WangFindApp(state: UiState, onAction: (Action) -> Unit) {
    val editor = if (state.granted && state.page == Page.SEARCH && !state.selecting) {
        remember(state.roots, state.picking) { SearchDraft(state.query) }
    } else null
    val model = editor?.display(state) ?: state
    if (editor != null) SideEffect { editor.committed(state.query) }
    val search = rememberSearchFrame(model)
    val pending = model.granted && pendingSearch(model)
    val display = search?.display(model) ?: model
    val screen = if (pending && display.selected.isNotEmpty()) display.copy(selected = emptySet()) else display
    CompositionLocalProvider(LocalPendingSearch provides pending) {
        WangFindWindow(screen) { action ->
            if (action !is Action.Do || action.allowedForPending(model)) {
                if (action is Action.Search) editor?.edit(action.query)
                if (search == null) onAction(action) else search.route(model, action, onAction)
            }
        }
    }
}

@Composable
internal fun TargetChangeFeedback(
    previous: DirectoryTarget?, current: DirectoryTarget?, session: Long, modifier: Modifier = Modifier
) {
    // Keep the notice after the old dialog is disposed, only for the replacement we observed.
    if (current == null) return
    val feedback = remember(session, current) {
        if (previous?.path == current.path && previous != current) SnackbarHostState() else null
    } ?: return
    LaunchedEffect(feedback) { feedback.showSnackbar("目标文件夹已变化，请重新确认") }
    SnackbarHost(feedback, modifier)
}

@Composable
private fun WangFindWindow(state: UiState, onAction: (Action) -> Unit) {
    WangFindTheme(state.theme, state.density) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                if (!state.granted) {
                    PermissionPage(state, onAction)
                } else {
                    val wide = maxWidth >= 600.dp
                    val compact = maxHeight < 300.dp
                    val pinnedTools = state.page == Page.FILES && maxHeight >= 460.dp
                    val shortLandscape = wide && maxHeight < 460.dp
                    val pinnedSearch = state.page == Page.SEARCH && !compact
                    val visibleFolder = state.path.takeIf { state.page == Page.FILES }
                    var starting by remember(state.page, visibleFolder, state.picking) { mutableStateOf(false) }
                    val choosing = state.selected.isNotEmpty() || starting
                    val startSelection = { starting = true }
                    BackHandler(enabled = starting && !state.selecting) { starting = false }
                    LaunchedEffect(state.selected.isNotEmpty(), state.error) {
                        if (state.selected.isNotEmpty() || !state.error.isNullOrBlank()) starting = false
                    }
                    val ime = WindowInsets.ime.getBottom(LocalDensity.current) > 0
                    val nav = state.page.isMain() && !choosing && !ime && !state.selecting
                    // Sorting, paging and scanner progress leave captured targets intact.
                    var panel by remember(state.accessSession, state.page, visibleFolder, state.picking,
                        state.query, state.filter, state.showHidden) { mutableStateOf<Panel?>(null) }
                    val obsolete = when (val current = panel) {
                        is Panel.Move -> !current.currentFor(state)
                        is Panel.Name -> current.entries.isEmpty() &&
                            (!state.directoryInScope || current.target == null || current.target != state.directoryTarget)
                        is Panel.New -> !state.directoryInScope || current.target != state.directoryTarget
                        else -> false
                    }
                    val previousTarget = if (obsolete) {
                        SideEffect { panel = null }
                        when (val current = panel) {
                            is Panel.Move -> current.request.target
                            is Panel.Name -> current.target
                            is Panel.New -> current.target
                            else -> null
                        }
                    } else null
                    val show: (Panel) -> Unit = { panel = it }
                    val focus = LocalFocusManager.current
                    val send: (Action) -> Unit = { action ->
                        if (action is Action.Select) starting = false
                        if (action !is Action.Search && action != Action.More) focus.clearFocus()
                        // Browsing changes the current selection scope. This also covers
                        // breadcrumbs, volume changes and search results containing folders.
                        if (action is Action.Browse && state.picking && state.selected.isNotEmpty()) {
                            if (state.page != Page.FILES || state.path != action.path) {
                                show(Panel.PickerFolder(action.path))
                            }
                        } else onAction(action)
                    }
                    // Keep search chrome stable across loading and ready frames. Never use
                    // these wrappers for file rows, selection, clipboard or modal actions.
                    val toolSend = rememberToolCallback(send)
                    val toolShow = rememberToolCallback(show)
                    Row(Modifier.fillMaxSize()) {
                        if (wide && nav) Navigation(state.page, rail = true, picking = state.picking, send = toolSend)
                        Column(Modifier.weight(1f).fillMaxHeight()) {
                            if (state.page == Page.SEARCH && !choosing) {
                                SearchInput(state.query, state.filter.active, { toolShow(Panel.Filters) }, toolSend)
                            } else {
                                Header(state, shortLandscape, choosing, startSelection, send, show)
                            }
                            if (pinnedTools && (!choosing || state.picking)) BrowserTools(state, send, show)
                            if (pinnedSearch && !choosing) PinnedSearchTools(
                                state, this@BoxWithConstraints.maxHeight, startSelection, toolSend, toolShow,
                            )
                            Box(Modifier.weight(1f).fillMaxWidth().enterMotion(state.page to visibleFolder)) {
                                WithThumbnails(state) {
                                    WithNameMeasure {
                                        ContentGrid(
                                            state, compact, pinnedTools, pinnedSearch, shortLandscape, choosing,
                                            startSelection, send, show, compactIme = compact && ime,
                                        )
                                    }
                                }
                                if (state.directoryInScope && (panel == null || obsolete)) {
                                    TargetChangeFeedback(previousTarget, state.directoryTarget,
                                        state.accessSession, Modifier.align(Alignment.TopCenter))
                                }
                            }
                            if (!compact && !state.picking) {
                                state.job?.let { job ->
                                    // Retire an in-flight press when the visible ticket changes.
                                    key(job.ticketId) { ProgressLine(job) { send(Action.CancelJob(job.ticketId)) } }
                                }
                            }
                            Box(Modifier.fillMaxWidth().enterMotion(
                                (state.selected.isNotEmpty() to (state.clipboard > 0)), duration = MotionTokens.quick,
                            )) {
                                if (starting && state.selected.isEmpty()) Hint("点按文件或文件夹进行选择")
                                else if (state.picking) {
                                    if (!state.selecting && (!ime || choosing || state.pickerBusy)) {
                                        AttachmentBar(state, send)
                                    }
                                } else BottomActions(state, send, show)
                            }
                            if (!wide && nav) Navigation(state.page, rail = false, picking = state.picking, send = toolSend)
                        }
                    }
                    if (state.selecting) {
                        SelectionProgress(state) { onAction(Action.CancelSelectionLoad) }
                    } else if (!obsolete) {
                        panel?.let {
                            val dispatch = if (state.picking && it !is Panel.PickerFolder) send else onAction
                            PanelHost(it, state, { next -> panel = next }, dispatch)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BottomActions(
    state: UiState,
    send: (Action) -> Unit,
    show: (Panel) -> Unit,
) {
    when {
        state.selecting -> Unit
        state.selected.isNotEmpty() -> {
            val chosen = remember(state.items, state.selected, state.offPage) { state.chosenRows() }
            if (chosen.size == state.selected.size) {
                ActionRow(chosen, state.page == Page.TRASH, menu = false, send = send, show = show)
            } else {
                Hint("列表已变化，请重新选择项目。")
            }
        }
        state.clipboard > 0 && state.page in listOf(Page.HOME, Page.SEARCH, Page.FILES) ->
            PasteBar(state, send, show)
    }
}

internal fun LazyGridScope.wide(content: @Composable () -> Unit) {
    item(span = { GridItemSpan(maxLineSpan) }) { Column(Modifier.fillMaxWidth()) { content() } }
}

private class DirectorySelection(var active: Boolean)

private class SearchAnchor(var query: String, var leadingTools: Int = 0)

@Composable
private fun ContentGrid(
    state: UiState,
    compact: Boolean,
    pinnedTools: Boolean,
    pinnedSearch: Boolean,
    shortLandscape: Boolean,
    choosing: Boolean,
    startSelection: () -> Unit,
    send: (Action) -> Unit,
    show: (Panel) -> Unit,
    compactIme: Boolean,
) {
    val page = state.page
    val shortBrowser = shortLandscape && page == Page.FILES
    val browsing = page != Page.STORAGE && page != Page.SETTINGS && (page != Page.SEARCH || state.searching)
    val loadingFeedback = showLoading(state)
    val pending = LocalPendingSearch.current
    val scan = state.scan.takeUnless { state.picking }
    val job = state.job.takeUnless { state.picking }
    val retryId = state.retryTicketId.takeUnless { state.picking }
    val grid = browsing && state.grid
    val minColumn = maxOf(
        DensityTokens.current.gridColumn,
        // Allow two full 48 dp actions and a thumbnail. Keep column count stable in selection mode.
        if (page == Page.HOME || page == Page.SEARCH) SpacingTokens.touch * 2 + IconTokens.tile else 0.dp,
        (104.dp * LocalDensity.current.fontScale).coerceAtMost(176.dp),
    )
    val favorites = remember(state.favorites) { state.favorites.toHashSet() }
    val locations = remember(page, state.items, state.roots) {
        distinctLocations(page, state.items, state.roots)
    }
    val terms = remember(page, state.query) { if (page == Page.SEARCH) visibleTerms(state.query) else emptyList() }
    val positions = remember(state.roots, state.picking) { DirectoryMemory() }
    val directory = state.directoryKey()
    val listState = key(page, directory, state.filter, state.sort, grid) { rememberLazyGridState() }

    // A group is only a presentation of this snapshot, never an entry in the file model.
    var expanded by remember(listState) { mutableStateOf(emptySet<ArrivalKey>()) }
    var showHistory by remember(listState) { mutableStateOf(false) }
    val arrivals = if (page == Page.HOME) {
        remember(state.items, state.roots, state.picking, state.filter, state.sort, grid, choosing, expanded, showHistory) {
            inboxRows(state, choosing, expanded, showHistory)
        }
    } else null
    val scrollingSearch = page == Page.SEARCH && !pinnedSearch && !choosing
    if (page == Page.SEARCH) {
        // Reuse the grid and drag subscription. Reset the anchor before the next measure,
        // even if the new query also contains the previously scrolled-to file.
        val anchor = remember(listState) { SearchAnchor(state.query) }
        // When typing directly in a short landscape window, the two tool rows
        // can fill the entire viewport. Scroll past only those rows, leaving
        // notices and in-progress operations visible. Both tools stay scrollable.
        val leadingTools = if (scrollingSearch && shortLandscape && compactIme &&
            browsing && state.items.isNotEmpty()
        ) 2 else 0
        SideEffect {
            if (anchor.query != state.query ||
                (leadingTools > anchor.leadingTools && listState.firstVisibleItemIndex == 0 &&
                    listState.firstVisibleItemScrollOffset == 0)
            ) {
                listState.requestScrollToItem(leadingTools)
            }
            anchor.query = state.query
            anchor.leadingTools = leadingTools
        }
    }
    val targeted = if (directory != null) state.focusedPath else null
    val scrollingTools = page == Page.FILES && !pinnedTools && (!choosing || state.picking)
    val resultTools = page != Page.SEARCH && !shortBrowser && !choosing &&
        (state.items.isNotEmpty() || state.error.isNullOrBlank() && !state.loading)
    var highlight by remember(listState) { mutableStateOf<String?>(null) }
    if (directory != null) {
        // Keep the content offset in sync with toolbars above the first file in the grid.
        val leading = (if (scrollingTools) 1 else 0) + (if (resultTools) 1 else 0) +
            (if (scan != null) 1 else 0) +
            (if (compact && job != null) 1 else 0) +
            (if (!state.error.isNullOrBlank() || retryId != null) 1 else 0)
        // Selection removes the count row and changes the available height.
        // Preserve an edge only when the user was already there. Otherwise
        // leave Compose's keyed file and pixel anchor alone.
        val selection = remember(listState) { DirectorySelection(choosing) }
        SideEffect {
            if (selection.active != choosing && targeted == null && state.items.isNotEmpty()) {
                if (listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0) {
                    listState.requestScrollToItem(0)
                } else if (!state.more && !listState.canScrollForward) {
                    listState.requestScrollToItem(leading + state.items.lastIndex)
                }
            }
            selection.active = choosing
        }
        val currentLeading by rememberUpdatedState(leading)
        DisposableEffect(listState, directory, positions) {
            onDispose {
                val first = listState.layoutInfo.visibleItemsInfo.firstOrNull()
                val anchor = first?.key as? String
                if (first != null && anchor != null) {
                    positions.save(directory, DirectoryMark(
                        anchor, first.index - currentLeading, listState.firstVisibleItemScrollOffset,
                    ))
                } else if (first?.index == 0) positions.save(directory, null)
            }
        }
        var restored by remember(listState, targeted) { mutableStateOf(false) }
        val ready = !state.loading && state.items.isNotEmpty() && state.error.isNullOrBlank()
        LaunchedEffect(listState, targeted, ready) {
            if (ready && !restored) {
                restored = true
                positions.restore(directory, state.items, targeted)?.let { destination ->
                    listState.scrollToItem(leading + destination.index, destination.pixels)
                    highlight = destination.highlight
                }
            }
        }
        LaunchedEffect(listState, highlight) {
            if (highlight != null) {
                delay(1600L)
                highlight = null
            }
        }
    }
    val focus = LocalFocusManager.current
    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start) focus.clearFocus()
        }
    }
    fun select(file: Entry) {
        if (state.selecting || file.pending || state.picking && !file.canAttach()) return
        val multiple = !state.picking || state.canPickMany
        if (multiple && state.selected.size >= state.selectionLimit && file.path !in state.selected) {
            show(Panel.SelectionLimit)
        } else {
            val paths = toggleSelection(state.selected, file.path, multiple)
            send(Action.Select(paths, file.takeIf { it.path in paths && it.identity.isNotBlank() }))
        }
    }
    fun open(file: Entry) {
        when {
            state.picking && file.dir -> send(Action.Browse(file.path))
            state.picking -> select(file)
            choosing -> select(file)
            page == Page.TRASH -> show(Panel.Menu(listOf(file)))
            file.pending -> show(Panel.Details(file))
            file.dir -> send(Action.Browse(file.path))
            else -> send(Action.Do(Op.OPEN, listOf(file)))
        }
    }
    LazyVerticalGrid(
        columns = if (grid) GridCells.Adaptive(minColumn) else GridCells.Fixed(1),
        modifier = Modifier.fillMaxSize().testTag("wangfind-content"),
        state = listState,
        contentPadding = PaddingValues(bottom = 12.dp),
    ) {
        if (page == Page.HOME && !choosing) wide { HomeStart(state, shortLandscape, send) }
        if (scrollingTools) wide { BrowserTools(state, send, show, shortBrowser) }
        if (scrollingSearch) {
            wide { SearchFilters(state, send, show) }
            if (browsing) wide { ResultsHeader(state, startSelection, send, show) }
        }
        if (pending && state.items.isNotEmpty() && state.error.isNullOrBlank()) {
            wide {
                Hint(if (state.picking) "系统尚未确认文件是否写入完成，暂时不能选择。" else PENDING_NOTICE)
            }
        }
        if (scan != null) {
            wide { ProgressLine(scan) { send(Action.CancelScan) } }
        }
        if (compact && job != null) {
            wide { key(job.ticketId) { ProgressLine(job) { send(Action.CancelJob(job.ticketId)) } } }
        }
        val error = state.error
        if (!error.isNullOrBlank()) {
            wide {
                key(retryId) { Failure(error) { send(if (retryId != null) Action.Retry(retryId) else Action.Refresh) } }
            }
        } else if (retryId != null) {
            wide { key(retryId) { Option(Icons.Default.Refresh, "重试上次操作") { send(Action.Retry(retryId)) } } }
        }
        when (page) {
            Page.SETTINGS -> settings(state, send, show)
            Page.STORAGE -> wide { StoragePage(state, send) }
            Page.SEARCH, Page.HOME -> {
                if (page == Page.HOME && state.filter.active) wide {
                    FiltersRow(
                        state.filter, { send(Action.ApplyFilter(it)) },
                        { focus.clearFocus(); show(Panel.Filters) }, search = false,
                        sizeLabel = null, chooseSize = { show(Panel.Size) },
                        sourceLabels = state.sourceLabels + state.items.map { it.source },
                    )
                }
                if (!browsing) {
                    searchIdeas(
                        if (state.picking || !state.recordSearch) emptyList() else state.history,
                        includePending = !state.picking,
                        run = { send(Action.Search(it)) },
                        clear = { show(Panel.ClearHistory) },
                    )
                }
            }
            Page.TRASH -> wide { Hint("还原时保留同名文件。恢复记录不完整的项目只能还原，无法永久删除。") }
            Page.DUPLICATES -> wide { Hint("优先比较同大小的非空文件，最多 2,000 项。请核对路径，望寻不会自动删除。") }
            else -> Unit
        }
        if (browsing) {
            if (resultTools) wide { ResultsHeader(state, startSelection, send, show) }
            items(
                items = arrivals?.items ?: state.items,
                key = { file -> file.path },
                contentType = { if (grid) "grid" else "row" },
            ) { file ->
                val group = arrivals?.groups?.get(file.path)
                ArrivalRow(group, toggle = { key ->
                    expanded = if (key in expanded) expanded - key else expanded + key
                }) {
                    FileTile(
                        file, page, grid, choosing, file.path in state.selected,
                        file.path in favorites, state.picking, terms,
                        hints = if (page == Page.SEARCH) state.hints[file.path] else null,
                        focused = file.path == highlight,
                        location = locations[file.path],
                        shortLandscape = shortLandscape,
                        compactIme = compactIme,
                        sort = state.sort,
                        onTap = { open(file) },
                        onSelect = { focus.clearFocus(); select(file) },
                        onMenu = { focus.clearFocus(); show(Panel.Menu(listOf(file))) },
                        onLocate = { send(Action.Do(Op.LOCATE, listOf(file))) },
                    )
                }
            }
            if (state.items.isEmpty() && !state.loading && state.error.isNullOrBlank()) {
                wide { EmptyFiles(state, pending, send) }
            }
        }
        if (state.loading) {
            if (loadingFeedback) wide {
                Busy(when (page) {
                    Page.SEARCH -> if (browsing) "正在搜索" else "正在加载搜索记录"
                    Page.DUPLICATES -> "正在比较文件内容"
                    else -> "正在加载"
                })
            }
        } else if (arrivals?.historyHidden == true && state.error.isNullOrBlank() && !state.selecting) {
            // Reveal the already loaded files first. A short preview must not
            // cause the pagination footer to fetch the entire index.
            wide {
                TextButton(onClick = { showHistory = true }, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Default.ExpandMore, null, Modifier.size(IconTokens.inline))
                    Spacer(Modifier.width(SpacingTokens.xs))
                    Text("显示更多历史文件")
                }
            }
        } else if (state.more && browsing && state.error.isNullOrBlank() && !state.selecting) {
            wide {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    TextButton(onClick = { send(Action.More) }) { Text("加载更多") }
                }
                // Folding a very large extraction can expose this footer immediately. Do not
                // auto-load every page merely because hundreds of members share one row.
                if (arrivals?.folded != true) {
                    // An indexed refresh can reject an old offset and replace an
                    // equally long page between frames. Re-arm only for a newly
                    // delivered listing, never for unrelated progress updates.
                    val generation = if (page == Page.SEARCH || page == Page.HOME) state.listingGeneration else 0L
                    LaunchedEffect(page, state.items.size, generation) { send(Action.More) }
                }
            }
        }
    }
}

@Composable
private fun EmptyFiles(state: UiState, pending: Boolean, send: (Action) -> Unit) {
    when {
        pending -> Empty(
            "没有匹配的待确认文件", "可放宽搜索条件或稍后再试。这里不显示临时文件和隐藏文件。",
            Icons.Default.HourglassTop,
        ) {
            if (state.filter.active) {
                OutlinedButton(onClick = { send(Action.ApplyFilter(Filter())) }) { Text("清除筛选") }
            } else {
                OutlinedButton(onClick = { send(Action.Refresh) }) { Text("重新检查") }
            }
        }
        state.filter.active && (state.page == Page.SEARCH || state.page == Page.HOME) ->
            Empty("没有匹配的文件", "可放宽时间、类型或来源条件。", Icons.Default.FilterAlt) {
                OutlinedButton(onClick = { send(Action.ApplyFilter(Filter())) }) { Text("清除筛选") }
            }
        state.page == Page.HOME && state.scan != null ->
            Empty("正在建立索引", "首次扫描会将已有文件记为历史记录。", Icons.AutoMirrored.Filled.ManageSearch)
        state.page == Page.HOME ->
            Empty("还没有新增文件", "使用浏览器下载文件后，可在这里查看。", Icons.Default.Inbox) {
                OutlinedButton(onClick = { send(Action.Refresh) }) { Text("检查文件变化") }
            }
        state.page == Page.SEARCH ->
            Empty("没有找到文件", "试试更短的关键词，或检查文件是否保存在可访问的目录中。", Icons.Default.Search)
        state.page == Page.TRASH ->
            Empty("回收站为空", "在望寻中移入回收站的文件会显示在这里。", Icons.Default.DeleteOutline)
        state.page == Page.RECENT ->
            Empty("尚无访问记录", "最近打开的文件会显示在这里。", Icons.Default.History)
        state.page == Page.FAVORITES ->
            Empty("还没有收藏", "从文件的更多操作菜单添加收藏。", Icons.Default.StarBorder)
        state.page == Page.DUPLICATES ->
            Empty("暂未发现重复文件", "仅比较已索引、可读取且内容已就绪的文件。", Icons.Default.ContentCopy)
        else ->
            Empty("这个文件夹是空的", when {
                state.picking -> "请前往其他目录选择文件。"
                state.page == Page.FILES && state.directoryTarget == null -> "无法确认目标文件夹，请刷新或重新选择。"
                else -> "可以新建文件夹或粘贴文件。"
            })
    }
}
