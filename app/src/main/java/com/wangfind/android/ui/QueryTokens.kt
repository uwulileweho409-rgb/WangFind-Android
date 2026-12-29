package com.wangfind.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wangfind.android.WangFind
import com.wangfind.android.index.QueryComposer
import com.wangfind.android.index.QueryField
import com.wangfind.android.index.QueryPart
import com.wangfind.android.model.Action
import com.wangfind.android.model.UiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

internal fun QueryPart.shortLabel(): String {
    val label = when (field) {
        QueryField.PATH -> value.trimEnd('/').substringAfterLast('/')
        QueryField.STATUS -> "待确认"
        else -> value
    }
    return field.title + " · " + displayText(label)
}

/** Nothing here owns a second query. Text edits and button edits share SearchDraft. */
@Composable
internal fun QueryTokens(
    state: UiState,
    send: (Action) -> Unit,
    open: (Panel.Commands) -> Unit,
) {
    val text = state.query
    if (text.isBlank()) return
    val parts = remember(text) { QueryComposer.parts(text) }
    val suggestions = remember(text) { QueryComposer.suggestions(text) }
    if (parts.isEmpty()) return
    val last = parts.last()
    val prefix = remember(text) { QueryComposer.prefix(text) }
    val hint = suggestions.isNotEmpty() && (
        prefix == null || prefix.value.isEmpty() || last.field != prefix.field ||
            prefix.field == QueryField.EXT && prefix.value.last() in ",，;；" ||
            prefix.field == QueryField.TYPE && QueryComposer.typeOptions.none { (key, aliases) ->
                key == prefix.value || aliases.any { it.equals(prefix.value, true) }
            }
        )
    // Plain words stay editable in the field and command list. Avoid moving the first
    // result on each space typed in a name containing more than one word.
    if (!hint && parts.all { it.field == QueryField.KEYWORD }) return
    val preferred = suggestions.singleOrNull()
    val completing = preferred == QueryField.EXT || preferred == QueryField.SOURCE
    val direct = if (preferred != null && (hint || completing)) {
        suggestedValues(state, preferred, prefix?.value.orEmpty()).filterNot {
            QueryComposer.completeValue(preferred, prefix?.value.orEmpty(), it) == prefix?.value
        }
    } else emptyList()
    val scroll = androidx.compose.foundation.lazy.rememberLazyListState()
    LaunchedEffect(hint, preferred, parts.size) {
        scroll.scrollToItem(if (hint) 0 else parts.lastIndex)
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = SpacingTokens.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LazyRow(
            modifier = Modifier.weight(1f).testTag("wf-predicates"),
            state = scroll,
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SpacingTokens.sm),
        ) {
            if (hint) {
                for (field in suggestions) item(key = "suggest-" + field.name) {
                    AssistChip(
                        modifier = Modifier.testTag("wf-hint-" + field.name),
                        onClick = { open(Panel.Commands(field, last.index)) },
                        label = { Text(if (field == QueryField.PATH) "选择目录" else "选择" + field.title) },
                        trailingIcon = { Icon(Icons.Default.ExpandMore, null) },
                    )
                }
            }
            fun directChoices() {
                if (preferred == null) return
                for (value in direct.take(12)) item {
                    AssistChip(
                        onClick = {
                            val full = QueryComposer.completeValue(preferred, prefix?.value.orEmpty(), value)
                            val next = QueryComposer.put(text, preferred, full, last.index)
                            if (next != null) send(Action.Search(next))
                            else open(Panel.Commands(preferred, last.index))
                        },
                        label = { Text(displayText(value), maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.widthIn(max = 180.dp)) },
                    )
                }
            }
            if (hint) directChoices()
            for (part in parts) {
                if (hint && part == last) continue
                item(key = "selected-" + part.index) {
                    val label = part.shortLabel()
                    Surface(shape = ShapeTokens.control, color = MaterialTheme.colorScheme.secondaryContainer) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                label, Modifier.widthIn(min = SpacingTokens.touch, max = 216.dp)
                                    .testTag("wf-edit-" + part.index)
                                    .semantics { contentDescription = "编辑$label" }
                                    .clickable(role = Role.Button) { open(Panel.Commands(part.field, part.index)) }
                                    .padding(start = SpacingTokens.md, top = SpacingTokens.md, bottom = SpacingTokens.md),
                                style = MaterialTheme.typography.labelLarge,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                            IconButton(
                                onClick = {
                                    val next = QueryComposer.remove(text, part.index)
                                    if (next != null) send(Action.Search(next))
                                    else open(Panel.Commands(part.field, part.index))
                                },
                                modifier = Modifier.testTag("wf-remove-" + part.index),
                            ) { Icon(Icons.Default.Close, "移除$label", Modifier.size(IconTokens.inline)) }
                        }
                    }
                }
            }
            if (!hint && completing) directChoices()
        }
        Tool(Icons.Default.RestartAlt, "清空所有条件和关键词") { send(Action.Search("", clearFilters = true)) }
    }
}

@Composable
internal fun suggestedValues(state: UiState, field: QueryField, value: String): List<String> {
    val suffix = value.substringAfterLast(',').substringAfterLast('，').substringAfterLast(';')
        .substringAfterLast('；').trim().trimStart('.')
    return when (field) {
        QueryField.TYPE -> QueryComposer.typeOptions.filter { (kind, aliases) ->
            (aliases + kind).any { it.startsWith(value, true) }
        }.keys.toList().ifEmpty { QueryComposer.typeOptions.keys.toList() }
        QueryField.EXT -> {
            val app = LocalContext.current.applicationContext as? WangFind
            var labels by remember(suffix, state.accessSession, state.showHidden) {
                mutableStateOf(emptyList<String>())
            }
            LaunchedEffect(suffix, state.accessSession, state.showHidden, state.roots) {
                if (app != null) {
                    delay(150)
                    labels = try {
                        app.index.extensionLabels(suffix, state.showHidden)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: android.database.SQLException) {
                        emptyList()
                    } catch (_: SecurityException) {
                        emptyList()
                    }
                }
            }
            val seen = remember(state.items) {
                state.items.asSequence().filter { !it.pending && !it.dir }
                    .map { it.ext }.filter(String::isNotBlank).distinct().take(48).toList()
            }
            (seen + labels).distinct().filter { it.startsWith(suffix, true) }
        }
        QueryField.SOURCE -> {
            val seen = remember(state.sourceLabels, state.items) {
                (state.items.asSequence().filter { !it.pending && !it.dir }.map { it.source }
                    .filter(String::isNotBlank).distinct().take(48).toList() + state.sourceLabels).distinct()
            }
            seen.filter { name -> name.contains(value, true) ||
                QueryComposer.sourceAliases[name].orEmpty().any { it.startsWith(value, true) } }
        }
        QueryField.DATE, QueryField.MODIFIED -> listOf("今天", "昨天")
        QueryField.SIZE -> listOf(">100MB", ">=1GB", "<1MB")
        QueryField.STATUS -> if (state.picking) emptyList() else listOf("待确认")
        QueryField.PATH -> emptyList()
        else -> remember(state.items, state.history, state.picking) {
            val recent = if (state.picking || !state.recordSearch) emptyList() else state.history.take(8)
                .flatMap { QueryComposer.parts(it) }
                .filter { it.field == QueryField.KEYWORD || it.field == QueryField.NAME || it.field == QueryField.FUZZY }
                .map { it.value }
            val names = state.items.take(12).map { if (it.dir) it.name else it.name.substringBeforeLast('.') }
            (recent + names).filter(String::isNotBlank).distinct().take(8)
        }
    }
}
