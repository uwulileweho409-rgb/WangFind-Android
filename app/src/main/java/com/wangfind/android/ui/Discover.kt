@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.wangfind.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import com.wangfind.android.index.QueryField
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wangfind.android.model.Action
import com.wangfind.android.model.Filter
import com.wangfind.android.model.Page
import com.wangfind.android.model.UiState
import com.wangfind.android.model.boundedSearch

internal val Filter.active: Boolean
    get() = kind.isNotBlank() || source.isNotBlank() || from != 0L || until != Long.MAX_VALUE

@Composable
internal fun HomeSearchEntry(modifier: Modifier, compact: Boolean, send: (Action) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier.clip(RoundedCornerShape(18.dp)).background(colors.surfaceContainer)
            .clickable(role = Role.Button) { send(Action.Go(Page.SEARCH)) }
            .heightIn(min = if (compact) SpacingTokens.touch else 52.dp)
            .padding(horizontal = if (compact) SpacingTokens.md else SpacingTokens.lg, vertical = SpacingTokens.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Default.Search, null, tint = colors.primary)
        Spacer(Modifier.width(SpacingTokens.sm))
        Text(
            "搜索文件名、拼音或路径", color = colors.onSurfaceVariant,
            style = if (compact) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun HomeStart(state: UiState, landscape: Boolean, send: (Action) -> Unit) {
    if (landscape) {
        var expanded by remember { mutableStateOf(false) }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = SpacingTokens.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(
                onClick = { expanded = !expanded },
                modifier = Modifier.heightIn(min = SpacingTokens.touch)
                    .semantics { stateDescription = if (expanded) "已展开" else "已收起" },
                contentPadding = PaddingValues(horizontal = SpacingTokens.sm, vertical = SpacingTokens.xs),
            ) {
                Text("分类")
                Icon(
                    if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    null, Modifier.size(IconTokens.inline),
                )
            }
            HomeQuickLinks(state, Modifier.weight(1f), send)
        }
        if (expanded) HomeCategories(state, send)
    } else {
        HomeSearchEntry(
            Modifier.fillMaxWidth().padding(horizontal = SpacingTokens.lg, vertical = SpacingTokens.xs),
            compact = false, send = send,
        )
        HomeCategories(state, send)
        HomeQuickLinks(state, Modifier.fillMaxWidth().padding(horizontal = SpacingTokens.sm), send)
    }
    HorizontalDivider(Modifier.padding(horizontal = 18.dp), color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
private fun HomeCategories(state: UiState, send: (Action) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val labelStyle = MaterialTheme.typography.labelMedium
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = SpacingTokens.sm, vertical = SpacingTokens.xs)) {
        // Allow one additional ideograph for 压缩包 without pushing it over the right edge.
        val glyph = with(LocalDensity.current) { labelStyle.fontSize.toDp() }
        val categories = kinds.take(5)
        val cell = maxWidth / categories.size
        val widest = (maxWidth - SpacingTokens.touch * (categories.size - 1)).coerceAtLeast(cell)
        Row(Modifier.fillMaxWidth()) {
            categories.forEach { kind ->
                val tint = kindColor(kind)
                val active = state.filter.kind == kind
                val slot = if (kind.length > 2) {
                    Modifier.width((glyph * kind.length + SpacingTokens.xs).coerceIn(cell, widest))
                } else Modifier.weight(1f)
                Column(
                    modifier = slot.clip(ShapeTokens.control)
                        .semantics { selected = active }
                        .clickable(role = Role.Button) {
                            send(Action.ApplyFilter(state.filter.copy(kind = if (active) "" else kind)))
                        }.padding(horizontal = 1.dp, vertical = SpacingTokens.xs),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(
                        Modifier.size(40.dp)
                            .background(if (active) tint else tint.copy(alpha = .12f), ShapeTokens.control),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (active) Icon(Icons.Default.Check, null, tint = colors.surface)
                        else Icon(kindIcon(kind), null, tint = tint)
                    }
                    Spacer(Modifier.height(SpacingTokens.xs))
                    Text(AnnotatedString(kind), Modifier.fillMaxWidth(), style = labelStyle, textAlign = TextAlign.Center)
                }
            }
        }
    }
}

@Composable
private fun HomeQuickLinks(state: UiState, modifier: Modifier, send: (Action) -> Unit) {
    BoxWithConstraints(modifier) {
        val shortcuts = if (state.picking) listOf(
            Triple("收藏夹", Icons.Default.Star, Page.FAVORITES),
            Triple("最近访问", Icons.Default.History, Page.RECENT),
        ) else listOf(
            Triple("收藏夹", Icons.Default.Star, Page.FAVORITES),
            Triple("最近访问", Icons.Default.History, Page.RECENT),
            Triple("回收站", Icons.Default.DeleteOutline, Page.TRASH),
        )
        val label = MaterialTheme.typography.labelLarge.fontSize
        val roomForText = with(LocalDensity.current) { label.toDp() } * 4
        val roomy = maxWidth / shortcuts.size >= roomForText + 40.dp
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            shortcuts.forEach { (label, icon, page) ->
                TextButton(
                    modifier = Modifier.weight(if (roomy) 1f else label.length.toFloat())
                        .heightIn(min = SpacingTokens.touch),
                    contentPadding = PaddingValues(horizontal = if (roomy) SpacingTokens.xs else 2.dp, vertical = SpacingTokens.xs),
                    onClick = { send(Action.Go(page)) },
                ) {
                    if (roomy) {
                        Icon(icon, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(SpacingTokens.xs))
                    }
                    Text(AnnotatedString(label), textAlign = TextAlign.Center)
                }
            }
        }
    }
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
internal fun SearchInput(
    query: String,
    filtered: Boolean,
    filter: () -> Unit,
    send: (Action) -> Unit,
) {
    // Keep the IME composition and selection through model echoes. A history or size
    // replacement starts a new edit at the end of the new text.
    var edited by remember { mutableStateOf(TextFieldValue(query, TextRange(query.length))) }
    val value = if (edited.text == query) edited else TextFieldValue(query, TextRange(query.length))
    if (edited !== value) SideEffect { edited = value }
    fun change(next: TextFieldValue) {
        val text = next.text.boundedSearch()
        val changed = edited.text != text
        edited = if (text === next.text) next else next.copy(text = text, composition = null)
        if (changed) send(Action.Search(text))
    }

    val focus = LocalFocusManager.current
    val requester = remember { FocusRequester() }
    val colors = MaterialTheme.colorScheme
    // At 150% the Android 12 CJK fallback line exceeds the Latin line. Changing
    // query script must not move the filters, result controls or the current touch target.
    val style = MaterialTheme.typography.bodyLarge
    val lineMin = with(LocalDensity.current) {
        maxOf(style.lineHeight.toDp(), style.fontSize.toDp() * TypographyTokens.searchMinimumEm)
    }
    val fieldMin = maxOf(SpacingTokens.touch, lineMin + SpacingTokens.sm * 2)
    Row(
        Modifier.fillMaxWidth().padding(start = 2.dp, end = 4.dp, top = 5.dp, bottom = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Tool(Icons.AutoMirrored.Filled.ArrowBack, "返回") {
            focus.clearFocus()
            send(Action.Back)
        }
        Row(
            Modifier.weight(1f).clip(RoundedCornerShape(18.dp)).background(colors.surfaceContainer)
                .heightIn(min = 48.dp).padding(start = 14.dp, end = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            InterceptPlatformTextInput(SearchKeyboard) {
                BasicTextField(
                    value = value,
                    onValueChange = ::change,
                    modifier = Modifier.weight(1f).focusRequester(requester)
                        .semantics { contentDescription = "搜索文件" }
                        .heightIn(min = fieldMin).padding(vertical = SpacingTokens.sm),
                    singleLine = true,
                    textStyle = style.copy(color = colors.onSurface),
                    cursorBrush = SolidColor(colors.primary),
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = {
                        send(Action.Submit)
                        focus.clearFocus()
                    }),
                    decorationBox = { field ->
                        Box(contentAlignment = Alignment.CenterStart) {
                            if (query.isEmpty()) Text(
                                "文件名、拼音或路径", color = colors.onSurfaceVariant,
                                style = style, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                            field()
                        }
                    },
                )
            }
            if (query.isNotEmpty()) {
                Tool(Icons.Default.Close, "清空关键词") {
                    change(TextFieldValue())
                    requester.requestFocus()
                }
            }
        }
        IconButton(onClick = { focus.clearFocus(); filter() }) {
            BadgedBox(badge = { if (filtered) Badge() }) {
                Icon(Icons.Default.Tune, "筛选条件")
            }
        }
    }
    LaunchedEffect(Unit) { if (query.isEmpty() && !filtered) requester.requestFocus() }
}

private data class FilterControl(
    val label: String,
    val active: Boolean,
    val open: () -> Unit,
)

@Composable
private fun RowScope.FilterButton(control: FilterControl, arrow: Boolean, scrollable: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Row(
        (if (scrollable) Modifier.widthIn(min = SpacingTokens.touch) else Modifier.weight(1f)).clip(ShapeTokens.control)
            .background(if (control.active) colors.primaryContainer else colors.surface)
            .semantics { selected = control.active }
            .clickable(role = Role.Button, onClick = control.open)
            .heightIn(min = SpacingTokens.touch)
            .padding(horizontal = if (scrollable) SpacingTokens.sm else SpacingTokens.xs,
                vertical = SpacingTokens.xs),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val ink = if (control.active) colors.onPrimaryContainer else colors.onSurfaceVariant
        Text(
            control.label, if (scrollable) Modifier else Modifier.weight(1f, fill = false),
            color = ink, textAlign = TextAlign.Center,
            style = MaterialTheme.typography.labelLarge, maxLines = if (scrollable) 1 else 2, overflow = TextOverflow.Ellipsis,
        )
        if (arrow && !control.active) {
            Icon(Icons.Default.ArrowDropDown, null, Modifier.size(IconTokens.inline), tint = ink)
        }
    }
}

@Composable
internal fun FiltersRow(
    filter: Filter,
    change: (Filter) -> Unit,
    expand: () -> Unit,
    search: Boolean,
    sizeLabel: String?,
    chooseSize: () -> Unit,
) = FiltersRow(filter, change, expand, search, sizeLabel, chooseSize, emptyList())

@Composable
internal fun FiltersRow(
    filter: Filter,
    change: (Filter) -> Unit,
    expand: () -> Unit,
    search: Boolean,
    sizeLabel: String?,
    chooseSize: () -> Unit,
    sourceLabels: List<String>,
    command: ((QueryField?) -> Unit)? = null,
) {
    var quickExpanded by remember(search) { mutableStateOf(false) }
    fun facet(field: QueryField) {
        if (command == null || filter.active) expand() else command(field)
    }
    val choices = buildList {
        add(FilterControl(filter.label.ifEmpty { "时间" }, filter.label.isNotEmpty()) { facet(QueryField.DATE) })
        add(FilterControl(filter.kind.ifEmpty { "类型" }, filter.kind.isNotEmpty()) { facet(QueryField.TYPE) })
        if (search) {
            add(FilterControl(sizeLabel ?: "大小", sizeLabel != null, chooseSize))
        }
        add(FilterControl(filter.source.ifEmpty { "来源" }, filter.source.isNotEmpty()) { facet(QueryField.SOURCE) })
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = SpacingTokens.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (command != null) {
            TextButton(
                onClick = { command(null) },
                contentPadding = PaddingValues(horizontal = SpacingTokens.sm),
                modifier = Modifier.testTag("wf-commands").semantics { contentDescription = "搜索指令" },
            ) { Text("指令", maxLines = 1) }
        }
        if (filter.active) {
            Tool(Icons.Default.RestartAlt, "清空时间、类型与来源") { change(Filter()) }
        }
        BoxWithConstraints(Modifier.weight(1f)) {
            val cell = maxWidth / choices.size
            val glyph = with(LocalDensity.current) { MaterialTheme.typography.labelLarge.fontSize.toDp() }
            // Reserve a full line for the threshold and unit (“100 MB”) when a size filter is active.
            val minimumGlyphs = if (search && sizeLabel != null) 4 else 2
            val minimum = maxOf(SpacingTokens.touch, glyph * minimumGlyphs + SpacingTokens.sm)
            val perLine = if (cell < minimum) 2 else choices.size
            if (command != null && cell < minimum) {
                // Keep one tool row on narrow or large-text screens. A second row
                // clips the first file's 48 dp actions when the IME is visible.
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically) {
                    listOf(choices[1], choices[2], choices[0], choices[3]).forEach {
                        FilterButton(it, arrow = false, scrollable = true)
                    }
                }
            } else Column {
                choices.chunked(perLine).forEach { line ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        line.forEach { FilterButton(it, cell >= minimum + IconTokens.action) }
                    }
                }
            }
        }
        Tool(
            if (quickExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
            if (quickExpanded) "收起快捷筛选" else "展开快捷筛选",
        ) { quickExpanded = !quickExpanded }
    }
    if (quickExpanded) FlowRow(
        Modifier.fillMaxWidth().padding(horizontal = SpacingTokens.lg),
        horizontalArrangement = Arrangement.spacedBy(SpacingTokens.sm),
    ) {
        val available = if (search) kinds + "文件夹" else sourceFilterLabels(sourceLabels, filter.source)
        val quick = if (search) available else (available.take(20) +
            listOf(filter.source).filter(String::isNotBlank)).distinct()
        val icons = if (search) emptyMap() else sourceFilterIcons()
        quick.forEach { item ->
            val active = if (search) item == filter.kind else item == filter.source
            FilterChip(
                selected = active,
                onClick = {
                    val value = if (active) "" else item
                    change(if (search) filter.copy(kind = value) else filter.copy(source = value))
                },
                label = {
                    val icon = icons[item]
                    if (icon.isNullOrBlank()) Text(displayText(item)) else SourceChipLabel(item, icon)
                },
            )
        }
        if (!search && available.size > quick.size) {
            AssistChip(onClick = expand, label = { Text("更多来源") })
        }
    }
}

// Each example occupies its own grid slot. Opening the empty field with the IME visible
// should not compose all of the off-screen examples only to dispose them on the first key.
internal fun LazyGridScope.searchIdeas(
    history: List<String>,
    includePending: Boolean,
    run: (String) -> Unit,
    clear: () -> Unit,
) {
    if (history.isNotEmpty()) wide {
        Section("最近搜索") { Tool(Icons.Default.DeleteOutline, "清空搜索历史", clear) }
        FlowRow(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            history.take(12).forEach { term ->
                SuggestionChip(
                    onClick = { run(term) },
                    label = { Text(displayText(term), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                )
            }
        }
    }
    wide { Section("试试这些搜索") }
    if (includePending) wide {
        Option(
            Icons.Default.HourglassTop, "is:pending", "查看系统尚未确认写入完成的文件，可加 ext:pdf 限定格式",
            trailing = { Icon(Icons.Default.NorthWest, null, tint = MaterialTheme.colorScheme.outline) },
        ) { run("is:pending") }
    }
    listOf(
        "bysj" to "用拼音首字母查找「毕业设计」",
        "概率" to "按中文关键词查找文件名",
        "今天 pdf" to "查找今天新增的 PDF",
        "微信 zip" to "按来源和格式查找压缩包",
        "ext:pdf" to "按扩展名查找文件",
        "size:>100MB" to "查找大于 100 MB 的文件",
        "~毕业" to "模糊搜索，两个字之间可以间隔其他内容",
        "path:Download" to "在路径中查找下载目录",
        "type:图片" to "按类别筛选照片和其他图片",
    ).forEach { (term, meaning) ->
        wide {
            Option(
                icon = Icons.Default.Search, label = term, description = meaning,
                trailing = { Icon(Icons.Default.NorthWest, null, tint = MaterialTheme.colorScheme.outline) },
            ) { run(term) }
        }
    }
}
