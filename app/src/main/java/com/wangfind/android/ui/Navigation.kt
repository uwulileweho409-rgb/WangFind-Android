package com.wangfind.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.automirrored.filled.ViewList
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wangfind.android.model.Action
import com.wangfind.android.model.Page
import com.wangfind.android.model.Sort
import com.wangfind.android.model.UiState

private data class Destination(
    val page: Page, val name: String, val filled: ImageVector, val outline: ImageVector,
)

private val destinations = listOf(
    Destination(Page.HOME, "首页", Icons.Default.Home, Icons.Outlined.Home),
    Destination(Page.FILES, "文件", Icons.Default.Folder, Icons.Outlined.Folder),
    Destination(Page.SEARCH, "搜索", Icons.Default.Search, Icons.Outlined.Search),
    Destination(Page.STORAGE, "存储", Icons.Default.PieChart, Icons.Outlined.PieChart),
)

private val pickerDestinations = destinations.filterNot { it.page == Page.STORAGE }

internal fun Page.isMain() = destinations.any { it.page == this }

@Composable
internal fun Navigation(page: Page, rail: Boolean, picking: Boolean = false, send: (Action) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val pages = if (picking) pickerDestinations else destinations
    val noInsets = WindowInsets(0, 0, 0, 0)
    if (rail) {
        NavigationRail(
            containerColor = colors.surfaceContainerLow, windowInsets = noInsets,
        ) {
            Column(
                Modifier.fillMaxHeight().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.Center,
            ) {
                pages.forEach { item ->
                    val selected = page == item.page
                    NavigationRailItem(
                        selected = selected,
                        onClick = { send(Action.Go(item.page)) },
                        icon = { Icon(if (selected) item.filled else item.outline, null) },
                        label = { Text(item.name) },
                    )
                }
            }
        }
    } else {
        NavigationBar(
            windowInsets = noInsets, containerColor = colors.surfaceContainerLow, tonalElevation = ElevationTokens.flat,
        ) {
            pages.forEach { item ->
                val selected = page == item.page
                NavigationBarItem(
                    selected = selected,
                    onClick = { send(Action.Go(item.page)) },
                    icon = { Icon(if (selected) item.filled else item.outline, null) },
                    label = { Text(item.name) },
                )
            }
        }
    }
}

private val Page.title: String
    get() = when (this) {
        Page.HOME -> "望寻"
        Page.FILES -> "文件"
        Page.SEARCH -> "搜索"
        Page.STORAGE -> "存储"
        Page.FAVORITES -> "收藏夹"
        Page.RECENT -> "最近访问"
        Page.SETTINGS -> "设置"
        Page.TRASH -> "回收站"
        Page.DUPLICATES -> "重复文件"
    }

@Composable
internal fun Header(
    state: UiState,
    shortLandscape: Boolean,
    choosing: Boolean,
    startSelection: () -> Unit,
    send: (Action) -> Unit,
    show: (Panel) -> Unit,
) {
    if (choosing) {
        SelectionHeader(state, send) { show(Panel.Selection) }
        return
    }
    val page = state.page
    val shortBrowser = shortLandscape && page == Page.FILES
    val shortHome = shortLandscape && page == Page.HOME
    val pickerFiles = state.picking && page == Page.FILES
    Row(
        Modifier.fillMaxWidth().heightIn(min = if (shortBrowser || shortHome) 48.dp else 56.dp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when {
            !page.isMain() || page == Page.FILES || state.picking ->
                Tool(Icons.AutoMirrored.Filled.ArrowBack, "返回") { send(Action.Back) }
            page == Page.HOME -> {
                Spacer(Modifier.width(12.dp))
                WangFindMark()
                Spacer(Modifier.width(8.dp))
            }
            else -> Spacer(Modifier.width(14.dp))
        }
        Text(
            when {
                state.picking && page.isMain() -> "选择文件"
                shortBrowser && state.directoryAvailable ->
                    if (state.more) "文件 · 已加载 ${state.items.size} 项" else "文件 · ${state.items.size} 项"
                else -> page.title
            },
            modifier = (if (shortHome) Modifier else Modifier.weight(1f)).semantics { heading() },
            style = if (shortBrowser || shortHome || pickerFiles) MaterialTheme.typography.titleMedium
                else MaterialTheme.typography.headlineSmall,
            maxLines = if (pickerFiles) 2 else 1, overflow = TextOverflow.Ellipsis,
        )
        if (shortHome) {
            HomeSearchEntry(
                Modifier.weight(1f).padding(horizontal = SpacingTokens.sm, vertical = SpacingTokens.xs),
                compact = true, send = send,
            )
        }
        if (shortBrowser && state.directoryAvailable) {
            ResultsActions(state.resultOptions(), true, startSelection, send, show)
        }
        if (page == Page.FILES) {
            Tool(Icons.Default.Search, "全局搜索") { send(Action.Go(Page.SEARCH)) }
        }
        if (page == Page.HOME && !state.picking) {
            Tool(Icons.Default.PendingActions, "任务管理") { send(Action.Tasks) }
        }
        if (page != Page.SETTINGS) {
            Tool(Icons.Default.Refresh, "刷新") { send(Action.Refresh) }
        }
        if (page == Page.HOME && !state.picking) {
            Tool(Icons.Default.Settings, "设置") { send(Action.Go(Page.SETTINGS)) }
        } else if (page == Page.FILES || page == Page.FAVORITES || page == Page.RECENT) {
            Tool(Icons.Default.MoreVert, "浏览选项") { show(Panel.View(state.directoryTarget)) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SelectionHeader(state: UiState, send: (Action) -> Unit, ranges: () -> Unit) {
    val title = MaterialTheme.typography.titleMedium
    val actionLabel = MaterialTheme.typography.labelLarge
    val multiple = !state.picking || state.canPickMany
    val range = state.requiresRangeChoice()
    val count = state.selected.size
    val atLimit = state.picking && count >= state.selectionLimit
    val actionPadding = PaddingValues(SpacingTokens.xs)
    val actions: @Composable () -> Unit = {
        if (multiple) {
            if (range) {
                TextButton(onClick = ranges, contentPadding = actionPadding) { Text(AnnotatedString("选择范围")) }
            } else {
                TextButton(
                    onClick = { send(Action.Select(actionablePaths(state.items, state.picking))) },
                    contentPadding = actionPadding,
                ) { Text(AnnotatedString("全选")) }
                TextButton(
                    onClick = { send(Action.Select(actionablePaths(state.items, state.picking) - state.selected)) },
                    contentPadding = actionPadding,
                ) { Text(AnnotatedString("反选")) }
            }
        }
    }
    BoxWithConstraints(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerLow)
            .padding(horizontal = SpacingTokens.xs),
    ) {
        val density = LocalDensity.current
        val glyph = with(density) { actionLabel.fontSize.toDp() }
        val controls = if (range) maxOf(64.dp, glyph * 4 + 8.dp) else maxOf(64.dp, glyph * 2 + 8.dp) * 2
        val titleSpace = with(density) { title.fontSize.toDp() } *
            (3.7f + count.toString().length * .62f + if (atLimit) 2.4f else 0f)
        val stack = multiple && maxWidth - SpacingTokens.touch - controls < titleSpace
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Tool(Icons.Default.Close, "取消选择") { send(Action.Select(emptySet())) }
                Column(Modifier.weight(1f)) {
                    val status = if (atLimit) "已选 $count/${state.selectionLimit} 项" else "已选 $count 项"
                    Text(AnnotatedString(status), Modifier.fillMaxWidth(), style = title)
                    if (state.more) FlowRow(
                        modifier = Modifier.semantics(mergeDescendants = true) {},
                        horizontalArrangement = Arrangement.spacedBy(SpacingTokens.sm),
                    ) {
                        Text("已加载 ${state.items.size} 项", style = MaterialTheme.typography.bodySmall)
                        Text("尚有更多", style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (!stack) actions()
            }
            if (stack) Row(Modifier.align(Alignment.End)) { actions() }
        }
    }
}

private data class ResultOptions(
    val page: Page, val sort: Sort, val grid: Boolean, val canSelect: Boolean,
)

private fun UiState.resultOptions() = ResultOptions(
    page, sort, grid, !picking && page == Page.FILES && items.any { !it.pending },
)

@Composable
internal fun ResultsHeader(
    state: UiState, startSelection: () -> Unit, send: (Action) -> Unit, show: (Panel) -> Unit,
) {
    val count = state.items.size
    val title = when (state.page) {
        Page.HOME -> "最近新增"
        Page.SEARCH -> "搜索结果"
        else -> if (state.more) "已加载 $count 项" else "$count 项"
    }
    val subtitle = when {
        state.page != Page.SEARCH || !state.error.isNullOrBlank() -> null
        state.loading && count == 0 -> null
        state.loading || state.more -> "已加载 $count 项"
        else -> "共 $count 项"
    }
    ResultsSection(title, subtitle, state.resultOptions(), startSelection, send, show)
}

@Composable
private fun ResultsSection(
    title: String, subtitle: String?, state: ResultOptions,
    startSelection: () -> Unit, send: (Action) -> Unit, show: (Panel) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val compact = maxWidth < 360.dp || LocalDensity.current.fontScale > 1.25f
        // The same grid/list action stays available in ViewOptions in narrow windows.
        val titleSize = MaterialTheme.typography.titleMedium.fontSize
        val minimumTitle = with(LocalDensity.current) { titleSize.toDp() } * 4 + SpacingTokens.xs
        val tools = if (state.page == Page.HOME) 4 else 3
        val hideGrid = state.page in listOf(Page.HOME, Page.SEARCH, Page.FILES) &&
            maxWidth - SpacingTokens.lg - SpacingTokens.sm - SpacingTokens.touch * tools < minimumTitle
        Section(title, subtitle, reserveSubtitle = state.page == Page.SEARCH) {
            ResultsActions(state, compact, startSelection, send, show, showGrid = !hideGrid)
        }
    }
}

@Composable
private fun ResultsActions(
    state: ResultOptions, compact: Boolean, startSelection: () -> Unit,
    send: (Action) -> Unit, show: (Panel) -> Unit, showGrid: Boolean = true,
) {
    if (state.page == Page.HOME) {
        if (compact) {
            Tool(Icons.Default.Tune, "筛选条件") { show(Panel.Filters) }
        } else TextButton(onClick = { show(Panel.Filters) }) {
            Icon(Icons.Default.Tune, null, Modifier.size(IconTokens.inline))
            Spacer(Modifier.width(SpacingTokens.xs))
            Text("筛选")
        }
    }
    if (state.canSelect) {
        TextButton(onClick = startSelection) {
            if (!compact) {
                Icon(Icons.Default.Checklist, null, Modifier.size(IconTokens.inline))
                Spacer(Modifier.width(SpacingTokens.xs))
            }
            Text("多选")
        }
    }
    if (state.page != Page.DUPLICATES && state.page != Page.TRASH && state.page != Page.RECENT) {
        val label = state.sort.titleFor(state.page)
        if (compact || state.page == Page.HOME) {
            Tool(Icons.AutoMirrored.Filled.Sort, "排序方式，当前为$label") { show(Panel.Order) }
        } else TextButton(onClick = { show(Panel.Order) }) {
            Icon(Icons.AutoMirrored.Filled.Sort, null, Modifier.size(IconTokens.inline))
            Spacer(Modifier.width(SpacingTokens.xs))
            Text(label)
        }
    }
    if (state.page == Page.HOME || state.page == Page.SEARCH) {
        Tool(Icons.Default.MoreVert, if (LocalPendingSearch.current) "显示选项" else "显示与选择") {
            show(Panel.View(null))
        }
    }
    if (showGrid) Tool(
        if (state.grid) Icons.AutoMirrored.Filled.ViewList else Icons.Default.GridView,
        if (state.grid) "切换为列表" else "切换为网格",
    ) { send(Action.ToggleGrid) }
}
