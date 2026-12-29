@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.wangfind.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import com.wangfind.android.index.QueryComposer
import com.wangfind.android.index.QueryField
import com.wangfind.android.index.QueryPart
import com.wangfind.android.model.Action
import com.wangfind.android.model.UiState

private val commandOrder = listOf(
    QueryField.PATH, QueryField.TYPE, QueryField.DATE, QueryField.EXT, QueryField.SIZE, QueryField.SOURCE,
    QueryField.MODIFIED, QueryField.KEYWORD, QueryField.NAME, QueryField.FUZZY, QueryField.STATUS,
)

private fun QueryField.help(): String = buildString {
    append(description)
    if (aliases.isNotEmpty()) append("\n").append(aliases.joinToString(" / "))
    append("    例如 ").append(example)
}

@Composable
internal fun QueryCommands(
    state: UiState, initial: Panel.Commands, close: () -> Unit, send: (Action.Search) -> Unit,
) {
    val text = state.query
    val parts = remember(text) { QueryComposer.parts(text) }
    var panel by remember { mutableStateOf(initial) }
    var error by remember(panel) { mutableStateOf<String?>(null) }
    val field = panel.field
    val index = panel.index
    val editing = index?.let { parts.getOrNull(it) }
    fun commit(next: String?) {
        if (next == null) error = "请检查格式和上下限。最多 24 个条件、1,024 个字符，原搜索已保留。"
        else send(Action.Search(next))
    }
    ModalBottomSheet(
        onDismissRequest = close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = ShapeTokens.sheet, tonalElevation = ElevationTokens.panel, dragHandle = null,
    ) {
        Column(
            Modifier.fillMaxWidth().testTag("wf-command-sheet")
                .imePadding().navigationBarsPadding().padding(vertical = SpacingTokens.sm),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = SpacingTokens.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (field != null) Tool(Icons.AutoMirrored.Filled.ArrowBack, "全部搜索指令") {
                    panel = Panel.Commands()
                }
                Text(
                    field?.title ?: "搜索指令",
                    Modifier.weight(1f).padding(start = SpacingTokens.sm).semantics { heading() },
                    style = MaterialTheme.typography.titleMedium,
                )
                if (editing != null) {
                    TextButton(onClick = { commit(QueryComposer.remove(text, editing.index)) }) { Text("移除") }
                } else if (field == null && state.searching) {
                    TextButton(onClick = { send(Action.Search("", clearFilters = true)) }) { Text("清空全部") }
                }
                Tool(Icons.Default.Close, "关闭指令") { close() }
            }
            key(panel) {
                Column(
                    Modifier.fillMaxWidth().testTag("wf-command-content")
                        .verticalScroll(rememberScrollState()).padding(bottom = SpacingTokens.lg),
                ) {
                    if (field == null) {
                        CommandCatalog(parts, state.filter.active) { panel = it }
                    } else {
                        val entered = if (editing == null) "" else {
                            val prefix = QueryComposer.prefix(text)
                            when {
                                prefix?.index == editing.index && prefix.field == field -> prefix.value
                                editing.field == field -> editing.value
                                else -> ""
                            }
                        }
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = SpacingTokens.lg),
                            verticalArrangement = Arrangement.spacedBy(SpacingTokens.sm),
                        ) {
                            CommandNote(field.help())
                            val apply: (String) -> Unit = { commit(QueryComposer.put(text, field, it, index)) }
                            when (field) {
                                QueryField.PATH -> PathChoices(state, entered, apply)
                                QueryField.TYPE -> TypeChoices(entered, apply)
                                QueryField.DATE, QueryField.MODIFIED, QueryField.SIZE -> QueryRangeControls(
                                    field, entered, apply,
                                ) { lower, upper -> commit(QueryComposer.putRange(text, field, lower, upper, index)) }
                                QueryField.STATUS -> if (state.picking) {
                                    CommandNote("选择附件时仅可访问已写入完成的文件。")
                                } else {
                                    AssistChip(onClick = { apply("待确认") }, label = { Text("待确认") })
                                }
                                else -> WordChoices(state, field, entered, apply)
                            }
                        }
                    }
                    error?.let { Hint(it, color = MaterialTheme.colorScheme.error) }
                }
            }
        }
    }
}

@Composable
private fun CommandCatalog(parts: List<QueryPart>, filtered: Boolean, open: (Panel.Commands) -> Unit) {
    if (parts.isNotEmpty()) {
        Text("已选条件", Modifier.padding(horizontal = SpacingTokens.lg), style = MaterialTheme.typography.labelLarge)
        parts.forEach { part ->
            Row(
                Modifier.fillMaxWidth().clickable(role = Role.Button) { open(Panel.Commands(part.field, part.index)) }
                    .testTag("wf-selected-" + part.index)
                    .heightIn(min = SpacingTokens.touch).padding(horizontal = SpacingTokens.lg),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(part.shortLabel(), Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                Icon(Icons.Default.Edit, "编辑条件", tint = MaterialTheme.colorScheme.primary)
            }
        }
        HorizontalDivider()
    }
    if (filtered) Hint("顶部筛选条件仍会同时生效。可在筛选中修改，也可清空全部。")
    Text(
        "添加条件", Modifier.padding(horizontal = SpacingTokens.lg, vertical = SpacingTokens.sm),
        style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
    )
    commandOrder.forEach { field ->
        Row(
            Modifier.fillMaxWidth().testTag("wf-command-" + field.name)
                .clickable(role = Role.Button) { open(Panel.Commands(field)) }
                .padding(horizontal = SpacingTokens.lg, vertical = SpacingTokens.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(SpacingTokens.xs)) {
                Text(field.title, style = MaterialTheme.typography.titleSmall)
                CommandNote(field.help())
            }
            Icon(Icons.Default.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun CommandNote(message: String) {
    Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun TypeChoices(initial: String, apply: (String) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(SpacingTokens.sm)) {
        QueryComposer.typeOptions.forEach { (label, aliases) ->
            FilterChip(
                selected = (aliases + label).any { it.equals(initial, true) },
                modifier = Modifier.testTag("wf-type-$label"),
                onClick = { apply(label) },
                label = { Text(label) },
            )
        }
    }
    CommandNote(QueryComposer.typeOptions.entries.joinToString("　") { (title, aliases) ->
        "$title " + aliases.joinToString(" / ")
    })
}

@Composable
private fun WordChoices(state: UiState, field: QueryField, initial: String, apply: (String) -> Unit) {
    var word by remember { mutableStateOf(initial) }
    val extensions = field == QueryField.EXT
    val source = field == QueryField.SOURCE
    var multiple by remember { mutableStateOf(false) }
    val suggestions = suggestedValues(state, field, if (multiple) "" else word)
    CommandInput(field.title, word, { word = it }, apply)
    if (extensions) {
        FilterChip(multiple, onClick = { multiple = !multiple },
            modifier = Modifier.testTag("wf-more-ext"), label = { Text("多选后缀") })
        if (multiple) CommandNote("可点选多个后缀，匹配其中任意一个。点输入框右侧的勾确认。")
    }
    val chosen = if (multiple) word.split(',', ';', '，', '；')
        .map { it.trim().removePrefix(".").lowercase() }.filter(String::isNotBlank).distinct()
        else emptyList()
    val select: (String) -> Unit = { value ->
        if (!multiple) {
            apply(QueryComposer.completeValue(field, word, value))
        } else {
            val key = value.lowercase()
            word = (if (key in chosen) chosen - key else chosen + key).joinToString(",")
        }
    }
    if (suggestions.isNotEmpty()) {
        CommandNote(if (extensions || source) "来自可见文件" else "搜索建议")
        ChoiceLabels(suggestions, chosen, select)
    }
    val examples = when {
        source -> QueryComposer.builtinSources
        extensions -> QueryComposer.commonExtensions
        field == QueryField.FUZZY -> listOf("毕计", "概统", "bg")
        else -> listOf("毕业设计", "报告", "合同", "简历")
    }.filterNot { it in suggestions }
    if (examples.isNotEmpty()) {
        CommandNote(if (source || extensions) "常用选项" else "试试这些词")
        ChoiceLabels(examples, chosen, select)
    }
    if (source) CommandNote("还可使用 wechat、qq、chatgpt。来源按已记录的证据判断。")
}

@Composable
private fun ChoiceLabels(items: List<String>, chosen: List<String>, apply: (String) -> Unit) {
    var limit by remember(items) { mutableIntStateOf(16) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(SpacingTokens.sm)) {
        items.take(limit).forEach { label ->
            FilterChip(label.lowercase() in chosen, onClick = { apply(label) }, label = {
                Text(displayText(label), maxLines = 2, overflow = TextOverflow.Ellipsis)
            })
        }
        if (limit < items.size) TextButton(onClick = { limit += 16 }) { Text("显示更多") }
    }
}

@Composable
internal fun CommandInput(label: String, value: String, change: (String) -> Unit, apply: (String) -> Unit) {
    OutlinedTextField(
        value = value, onValueChange = change, singleLine = true,
        label = { Text(label) }, modifier = Modifier.fillMaxWidth().testTag("wf-command-input"),
        trailingIcon = {
            IconButton(
                onClick = { apply(value) }, enabled = value.isNotBlank(),
                modifier = Modifier.testTag("wf-command-apply"),
            ) { Icon(Icons.Default.Check, "应用条件") }
        },
    )
}
