package com.wangfind.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.snapping.SnapPosition
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ViewList
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.wangfind.android.model.Action
import com.wangfind.android.model.DirectoryTarget
import com.wangfind.android.model.Page
import com.wangfind.android.model.UiState

internal val UiState.directoryInScope: Boolean
    get() = page == Page.FILES && granted && path.isNotEmpty() && roots.keys.any { root ->
        path == root || path.startsWith(root.trimEnd('/') + "/")
    } && error.isNullOrBlank()

internal val UiState.directoryAvailable: Boolean
    get() = directoryInScope && (items.isNotEmpty() || !loading)

@Composable
internal fun BrowserTools(
    state: UiState,
    dispatch: (Action) -> Unit,
    show: (Panel) -> Unit,
    compact: Boolean = false,
) {
    val tabs = state.tabs.size > 1 && !state.picking
    if (compact && tabs) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { DirectoryTabs(state, dispatch) }
            Box(Modifier.weight(1f)) { Breadcrumbs(state, dispatch, show) }
        }
    } else {
        if (tabs) DirectoryTabs(state, dispatch)
        Breadcrumbs(state, dispatch, show)
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
private fun DirectoryTab(
    name: String, active: Boolean, index: Int, dispatch: (Action) -> Unit, modifier: Modifier,
    shared: Int = 0,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier.padding(horizontal = SpacingTokens.xs)
            .background(if (active) colors.secondaryContainer else colors.surfaceContainerLow, ShapeTokens.surface),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.weight(1f).clip(ShapeTokens.surface).selectable(
                active, role = Role.Tab, onClick = { dispatch(Action.Tab(index)) },
            ).heightIn(min = SpacingTokens.touch).padding(start = SpacingTokens.sm),
            contentAlignment = Alignment.Center,
        ) {
            val color = if (active) colors.onSecondaryContainer else colors.onSurfaceVariant
            val style = MaterialTheme.typography.titleSmall
            if (shared > 0) {
                // Keep the distinct part in view and expose the complete original to accessibility.
                val suffix = remember(name, shared) { tabSuffixStart(name, shared) }
                WithNameMeasure {
                    FileNameText(AnnotatedString(name), suffix, style, color, lines = 1, centered = true)
                }
            } else {
                Text(AnnotatedString(name), maxLines = 1, overflow = TextOverflow.Ellipsis, style = style, color = color)
            }
        }
        Tool(Icons.Default.Close, "关闭标签 $name") { dispatch(Action.Tab(index, close = true)) }
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun DirectoryTabs(state: UiState, dispatch: (Action) -> Unit) {
    val scroll = rememberLazyListState()
    val names = remember(state.tabs, state.roots) { directoryTabLabels(state.tabs, state.roots) }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = SpacingTokens.xs)) {
        val room = maxWidth - SpacingTokens.touch // reserve the add button
        val minTabWidth = 120.dp
        val capacity = (room / minTabWidth).toInt().coerceAtLeast(1)
        val style = MaterialTheme.typography.titleSmall
        val density = LocalDensity.current
        // The actual words can exceed four em even at 411 dp. Match the
        // separately rounded paddings and 48 dp actions in DirectoryTab.
        val canStack = constraints.hasBoundedHeight && maxHeight >= 460.dp
        var shared = 0
        val crowded = if (names.size == 2 && capacity >= 2) {
            val measure = rememberTextMeasurer(cacheSize = 4)
            val action = with(density) { SpacingTokens.touch.roundToPx() }
            val trim = with(density) { 2 * SpacingTokens.xs.roundToPx() + SpacingTokens.sm.roundToPx() }
            val roomForPair = (constraints.maxWidth - action) / 2 - action - trim
            val roomForOne = constraints.maxWidth - (if (canStack) 2 else 3) * action - trim
            fun width(name: String) = measure.measure(name, style = style, maxLines = 1).size.width
            val first = width(names[0])
            val second = width(names[1])
            if (minOf(first, second) > roomForOne && names[0].first() == names[1].first()) {
                val prefix = names[0].commonPrefixWith(names[1]).length
                val shown = measure.measure(
                    names[0], style = style, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    constraints = Constraints(maxWidth = roomForOne.coerceAtLeast(0)),
                )
                if (shown.getLineEnd(0, visibleEnd = true) <= prefix) shared = prefix
            }
            // Short windows keep both tabs directly accessible if either name fits.
            (if (canStack) maxOf(first, second) else minOf(first, second)) > roomForPair
        } else false
        val stack = crowded && canStack
        val overflow = crowded || state.tabs.size > capacity
        val strip = if (overflow) room - SpacingTokens.touch else room
        val slots = if (crowded) 1 else (strip / minTabWidth).toInt().coerceIn(1, state.tabs.size)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (stack) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(SpacingTokens.xs)) {
                    names.forEachIndexed { index, name ->
                        DirectoryTab(name, index == state.tab, index, dispatch, Modifier.fillMaxWidth(), shared)
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(SpacingTokens.xs)) {
                    TabChooser(state, dispatch)
                    Tool(Icons.Default.AddToPhotos, "添加标签页") { dispatch(Action.AddTab) }
                }
            } else {
                LazyRow(
                    modifier = Modifier.weight(1f),
                    state = scroll,
                    flingBehavior = rememberSnapFlingBehavior(scroll, SnapPosition.Start),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    items(state.tabs.size) { index ->
                        DirectoryTab(
                            names[index], index == state.tab, index, dispatch,
                            Modifier.fillParentMaxWidth(1f / slots), shared,
                        )
                    }
                }
                if (overflow) TabChooser(state, dispatch)
                Tool(Icons.Default.AddToPhotos, "添加标签页") { dispatch(Action.AddTab) }
                LaunchedEffect(state.tab, state.tabs.size, slots) {
                    val first = scroll.firstVisibleItemIndex
                    if (state.tab !in first until first + slots || scroll.firstVisibleItemScrollOffset != 0) {
                        scroll.scrollToItem(state.tab.coerceIn(0, state.tabs.size - slots))
                    }
                }
            }
        }
    }
}

@Composable
private fun TabChooser(state: UiState, dispatch: (Action) -> Unit) {
    var expanded by remember(state.tabs) { mutableStateOf(false) }
    Box {
        Tool(Icons.Default.Tab, "全部标签页") { expanded = true }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            val paths = state.tabs.map(::displayText)
            val numbered = paths.distinct().size != paths.size
            paths.forEachIndexed { index, path ->
                DropdownMenuItem(
                    text = {
                        Text(if (numbered) "${index + 1} · $path" else path)
                    },
                    leadingIcon = {
                        if (index == state.tab) Icon(Icons.Default.Check, "当前标签页")
                        else Icon(Icons.Default.Folder, null)
                    },
                    onClick = { expanded = false; dispatch(Action.Tab(index)) },
                )
            }
        }
    }
}

/** Nearest ancestors first. Never start a row midway through the previous label. */
internal fun visibleTrailStart(
    count: Int, available: Int, chooser: Int, separator: Int, measured: (Int) -> Int,
): Int {
    if (count <= 1) return 0
    var first = count - 1
    var used = 0
    for (index in count - 1 downTo 0) {
        used += measured(index)
        if (index != count - 1) used += separator
        if (used > available) break
        if (index == 0) return 0
        if (used + chooser + separator <= available) first = index
    }
    return first
}

@Composable
private fun Breadcrumbs(state: UiState, dispatch: (Action) -> Unit, show: (Panel) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val trail = remember(state.path, state.roots) { pathTrail(state.path, state.roots) }
    val style = MaterialTheme.typography.titleSmall
    val measure = rememberTextMeasurer(cacheSize = 10)
    Row(
        Modifier.fillMaxWidth().padding(start = 8.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (state.roots.size > 1) {
            Tool(Icons.Default.Storage, "切换存储位置") { show(Panel.Roots) }
        }
        BoxWithConstraints(Modifier.weight(1f)) {
            val density = LocalDensity.current
            val available = constraints.maxWidth
            val first = remember(trail, available, density, style, measure) {
                with(density) {
                    val target = SpacingTokens.touch.roundToPx()
                    val margin = 2 * SpacingTokens.sm.roundToPx()
                    visibleTrailStart(trail.size, available, target, 18.dp.roundToPx()) { index ->
                        val text = measure.measure(trail[index].second, style = style, maxLines = 1)
                        (text.size.width + margin).coerceAtLeast(target)
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (first > 0) {
                    Tool(Icons.Default.AccountTree, "展开完整路径") { show(Panel.Trail) }
                }
                for (index in first until trail.size) {
                    val (path, title) = trail[index]
                    if (index != 0) {
                        Icon(Icons.Default.ChevronRight, null, Modifier.size(18.dp), tint = colors.outline)
                    }
                    val last = index == trail.lastIndex
                    val cell = if (last) Modifier.weight(1f, fill = false) else Modifier
                    Box(
                        cell.clip(ShapeTokens.control).clickable(role = Role.Button) {
                            dispatch(Action.Browse(path))
                        }.heightIn(min = SpacingTokens.touch).widthIn(min = SpacingTokens.touch)
                            .padding(horizontal = SpacingTokens.sm),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            AnnotatedString(title), maxLines = 1, overflow = TextOverflow.Ellipsis,
                            color = if (last) colors.primary else colors.onSurfaceVariant, style = style,
                        )
                    }
                }
            }
        }
        if (!state.picking && state.directoryAvailable) {
            key(state.directoryTarget) {
                Tool(Icons.Default.CreateNewFolder, "新建或导入") { show(Panel.New(state.directoryTarget)) }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TrailPicker(state: UiState, close: () -> Unit, dispatch: (Action) -> Unit) {
    val trail = remember(state.path, state.roots) { pathTrail(state.path, state.roots) }
    ModalBottomSheet(
        onDismissRequest = close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = ShapeTokens.sheet, tonalElevation = ElevationTokens.panel,
    ) {
        LazyColumn(Modifier.fillMaxWidth().imePadding().navigationBarsPadding()) {
            item { Section("完整路径", displayText(state.path)) }
            items(trail.size) { index ->
                val (path, title) = trail[index]
                Option(
                    if (index == 0) Icons.Default.Storage else Icons.Default.Folder,
                    title,
                    trailing = {
                        if (index == trail.lastIndex) Icon(Icons.Default.Check, "当前位置")
                    },
                ) { dispatch(Action.Browse(path)) }
            }
        }
    }
}

@Composable
internal fun PasteBar(state: UiState, dispatch: (Action) -> Unit, show: (Panel) -> Unit) {
    val count = state.clipboard
    val request = Action.Paste(state)
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().background(colors.secondaryContainer).padding(horizontal = 4.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        key(request.clipboardRevision) {
            Tool(Icons.Default.Close, "取消待处理操作") { dispatch(Action.ClearClipboard(request.clipboardRevision)) }
        }
        Text(
            if (state.cut) "待移动 $count 项" else "待复制 $count 项",
            Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = colors.onSecondaryContainer,
        )
        if (state.directoryAvailable && state.directoryTarget == null) {
            Text("无法确认目标文件夹", style = MaterialTheme.typography.labelLarge, color = colors.onSecondaryContainer)
        } else if (state.directoryAvailable) {
            // Retire a press that began before the clipboard or destination changed.
            key(request) {
                Button(
                    onClick = { if (request.cut) show(Panel.Move(request)) else dispatch(request) },
                    enabled = state.path.isNotEmpty() && state.job == null,
                ) { Text("粘贴到这里") }
            }
        } else if (state.page == Page.FILES) {
            Text("请切换目录", style = MaterialTheme.typography.labelLarge, color = colors.onSecondaryContainer)
        } else {
            TextButton(onClick = { dispatch(Action.Go(Page.FILES)) }) { Text("选择位置") }
        }
        Spacer(Modifier.width(6.dp))
    }
}

@Composable
internal fun ViewOptions(
    state: UiState, target: DirectoryTarget?, dispatch: (Action) -> Unit, ranges: () -> Unit
) {
    val canCreate = !state.picking && state.page == Page.FILES
    if (canCreate) {
        Option(Icons.Default.AddBox, "新建标签页") { dispatch(Action.AddTab) }
        Option(Icons.Default.ViewColumn, "双窗口", "并排浏览两个文件夹") { dispatch(Action.Dual) }
        if (state.directoryAvailable && target != null && target == state.directoryTarget) {
            Option(Icons.Default.FileDownload, "从系统文件选择器导入") { dispatch(Action.Import(target)) }
        } else if (state.directoryAvailable && target != state.directoryTarget) {
            Hint("导入目标已变化，请重新打开浏览选项")
        }
    }
    if (!state.picking) Option(Icons.Default.PendingActions, "任务管理") { dispatch(Action.Tasks) }
    if (state.roots.isNotEmpty() && state.page == Page.FILES) {
        Section("存储位置")
        state.roots.forEach { (path, name) ->
            Option(Icons.Default.Storage, name, displayText(path)) { dispatch(Action.Browse(path)) }
        }
    }
    Section("显示")
    Option(
        icon = if (state.grid) Icons.AutoMirrored.Filled.ViewList else Icons.Default.GridView,
        label = if (state.grid) "切换为列表" else "切换为网格",
    ) { dispatch(Action.ToggleGrid) }
    val pending = LocalPendingSearch.current
    if (!pending) {
        ToggleOption(Icons.Default.Visibility, "显示隐藏文件", state.showHidden) { dispatch(Action.ToggleHidden) }
    }
    Option(Icons.Default.Refresh, "刷新") { dispatch(Action.Refresh) }
    if (state.items.isNotEmpty() && (!state.picking || state.canPickMany) && !pending) {
        if (state.requiresRangeChoice()) {
            Option(
                Icons.Default.SelectAll, "选择范围",
                if (state.more) "跨页或仅选择已加载的项目" else "查看批量选择上限", action = ranges,
            )
        } else if (actionablePaths(state.items, state.picking).isNotEmpty()) {
            Option(Icons.Default.SelectAll, "全选") {
                dispatch(Action.Select(actionablePaths(state.items, state.picking)))
            }
        }
    }
}
