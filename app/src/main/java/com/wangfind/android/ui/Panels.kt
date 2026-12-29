package com.wangfind.android.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.NoteAdd
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.wangfind.android.model.Action
import com.wangfind.android.model.DirectoryTarget
import com.wangfind.android.model.Entry
import com.wangfind.android.model.mayPurge
import com.wangfind.android.model.Op
import com.wangfind.android.model.Page
import com.wangfind.android.model.Sort
import com.wangfind.android.model.UiState

internal enum class Naming(val heading: String) {
    DIRECTORY("新建文件夹"), FILE("新建文件"), RENAME("重命名"), BATCH("批量重命名"),
    ZIP("创建 ZIP 压缩包"), UNZIP("解压到新文件夹")
}

internal sealed interface Panel {
    data class Commands(
        val field: com.wangfind.android.index.QueryField? = null, val index: Int? = null,
    ) : Panel
    data object Filters : Panel
    data object Size : Panel
    data object Roots : Panel
    data object Trail : Panel
    data class PickerFolder(val path: String) : Panel
    data class View(val target: DirectoryTarget?) : Panel
    data object Selection : Panel
    data object SelectionLimit : Panel
    data object Order : Panel
    data class New(val target: DirectoryTarget?) : Panel
    data object Sources : Panel
    data object Rules : Panel
    data object Rebuild : Panel
    data object ClearHistory : Panel
    data class Menu(val entries: List<Entry>) : Panel
    data class Details(val item: Entry) : Panel
    data class Name(
        val kind: Naming, val entries: List<Entry> = emptyList(), val target: DirectoryTarget? = null
    ) : Panel
    data class Remove(val entries: List<Entry>, val purge: Boolean) : Panel
    data class Move(val request: Action.Paste) : Panel {
        // An empty directory can be temporarily loading again during a background scan.
        // Keep the user's question, but never send a move while the destination is pending.
        fun currentFor(state: UiState): Boolean = state.directoryInScope && !state.picking &&
            !state.selecting && state.selected.isEmpty() && request.matchesDestination(state.path, state.directoryTarget) &&
            request.cut && request.matchesClipboard(state)

        fun canConfirm(state: UiState): Boolean =
            currentFor(state) && !state.loading && state.job == null
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Sheet(close: () -> Unit, content: @Composable () -> Unit) {
    ModalBottomSheet(
        onDismissRequest = close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = ShapeTokens.sheet, tonalElevation = ElevationTokens.panel,
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .imePadding().navigationBarsPadding().padding(bottom = 12.dp),
        ) { content() }
    }
}

@Composable
internal fun PanelHost(
    panel: Panel,
    state: UiState,
    set: (Panel?) -> Unit,
    onAction: (Action) -> Unit,
) {
    // Once a different target was observed, another page cannot revive this prompt.
    val rejected = remember(panel) { mutableStateOf<Entry?>(null) }
    val conflict = rejected.value ?: remember(panel, state.items) { panel.targetConflict(state.items) }
    if (conflict != null) {
        SideEffect { rejected.value = conflict }
        AlertDialog(
            onDismissRequest = { set(null) },
            title = { Text("文件状态已变化") },
            text = { Text(when {
                conflict.pending -> "文件仍在写入，请完成后再试。"
                state.page == Page.TRASH -> "回收记录已变化，未执行操作。"
                else -> "原文件已被替换或修改，请重新选择。"
            }) },
            confirmButton = { TextButton(onClick = { set(null) }) { Text("返回列表") } },
        )
        return
    }
    key(panel) {
        // A dialog can transition or submit only once. Disposing it (including
        // a replacement or revocation) retires captured callbacks synchronously.
        val open = remember { mutableStateOf(true) }
        DisposableEffect(Unit) { onDispose { open.value = false } }
        fun transition(next: Panel?) {
            if (!open.value) return
            open.value = false
            set(next)
        }
        fun close() = transition(null)
        fun dispatch(action: Action) {
            if (!open.value) return
            close()
            if (action is Action.Do && action.op == Op.LOCATE && action.entries.singleOrNull()?.pending == true) {
                // A pending file may only navigate to its currently listed parent.
                val pending = action.entries.single()
                val row = state.items.singleOrNull { it.path == pending.path && it.pending } ?: return
                onAction(action.copy(entries = listOf(row)))
            } else onAction(action)
        }
        when (panel) {
            is Panel.Commands -> QueryCommands(state, panel, ::close) { dispatch(it) }
            Panel.Filters -> Sheet(::close) {
                DateFilters(
                    state.filter, state.page == Page.SEARCH,
                    state.sourceLabels + state.items.map { it.source },
                    manageSources = if (state.picking) null else ({ set(Panel.Sources) }),
                ) { dispatch(Action.ApplyFilter(it)) }
            }
            Panel.Size -> Sheet(::close) {
                SizeOptions(SizeQuery(state.query)) { dispatch(Action.Search(it)) }
            }
            Panel.Trail -> TrailPicker(state, ::close, ::dispatch)
            is Panel.PickerFolder -> Confirm(
                title = "切换文件夹？",
                message = "进入其他文件夹会取消当前已选的 ${state.selected.size} 项。\n${displayText(panel.path)}",
                accept = "切换文件夹", close = ::close,
            ) { dispatch(Action.Browse(panel.path)) }
            Panel.Roots -> Sheet(::close) {
                Section("存储位置")
                state.roots.forEach { (path, name) ->
                    Option(Icons.Default.Storage, name, displayText(path)) { dispatch(Action.Browse(path)) }
                }
            }
            is Panel.View -> Sheet(::close) { ViewOptions(state, panel.target, ::dispatch) { set(Panel.Selection) } }
            Panel.Selection -> Sheet(::close) { SelectionOptions(state, ::dispatch) }
            Panel.SelectionLimit -> SelectionLimit(state.selectionLimit, ::close)
            Panel.Order -> Sheet(::close) {
                Section("排序方式")
                Sort.entries.filter { it.displayOrderFor(state.page) == it }.forEach { order ->
                    val current = order == state.sort.displayOrderFor(state.page)
                    val icon = when (order) {
                        Sort.NAME -> Icons.Default.SortByAlpha
                        Sort.SIZE -> Icons.Default.DataUsage
                        Sort.TYPE -> Icons.Default.Category
                        else -> Icons.Default.Schedule
                    }
                    Option(
                        icon, order.titleFor(state.page),
                        trailing = { if (current) Icon(Icons.Default.Check, "已选择", tint = MaterialTheme.colorScheme.primary) },
                    ) { dispatch(Action.Order(order)) }
                }
            }
            is Panel.New -> Sheet(::close) {
                Section("新建或导入", displayText(state.path))
                if (panel.target != null) {
                    Option(Icons.Default.CreateNewFolder, "新建文件夹") {
                        transition(Panel.Name(Naming.DIRECTORY, target = panel.target))
                    }
                    Option(Icons.AutoMirrored.Filled.NoteAdd, "新建文件") {
                        transition(Panel.Name(Naming.FILE, target = panel.target))
                    }
                    Option(Icons.Default.FileDownload, "从系统文件选择器导入") { dispatch(Action.Import(panel.target)) }
                } else Hint("无法确认目标文件夹，请重新选择")
                Option(Icons.Default.AddBox, "新建标签页") { dispatch(Action.AddTab) }
            }
            Panel.Rebuild -> Confirm(
                "重新建立索引？", "重建期间搜索结果可能不完整。此操作只更新望寻的索引，不会删除存储中的文件。",
                "重建", ::close,
            ) { dispatch(Action.Rebuild) }
            Panel.ClearHistory -> Confirm(
                "清空搜索历史？", "已保存的搜索词将从本机移除。此操作无法撤销。", "清空", ::close,
                danger = true,
            ) { dispatch(Action.ClearHistory) }
            Panel.Sources -> SourceManagementDialog(
                close = ::close, onChanged = { onAction(Action.SourceRulesChanged) },
                onRefresh = { onAction(Action.RefreshSourceClassification) }
            )
            Panel.Rules -> IgnoreDialog(state.ignored, ::close) { dispatch(Action.Ignore(it)) }
            is Panel.Menu -> Sheet(::close) {
                ItemMenu(panel.entries, state, ::dispatch, ::transition)
            }
            is Panel.Details -> Sheet(::close) {
                Properties(panel.item, state.page) { op -> dispatch(Action.Do(op, listOf(panel.item))) }
            }
            is Panel.Name -> NameDialog(
                panel, ::close, ::dispatch, enabled = panel.entries.isNotEmpty() || state.directoryAvailable
            )
            is Panel.Move -> {
                val valid = panel.canConfirm(state)
                Confirm(
                    "移动 ${panel.request.count} 项？",
                    "目标文件夹\n${displayText(panel.request.path)}\n\n移动成功后，原位置将不再保留这些项目。跨存储移动会将原件放入原存储的回收站。",
                    "移动", ::close, enabled = valid,
                ) { if (valid) dispatch(panel.request) }
            }
            is Panel.Remove -> {
                val purge = panel.purge
                val count = panel.entries.size
                val title = if (purge) "永久删除 $count 项？" else "将 $count 项移入回收站？"
                val warning = if (purge) {
                    "所选文件和文件夹内的所有内容将永久删除，无法恢复。"
                } else {
                    "移入后原位置将不再显示这些项目，可在望寻的回收站还原。"
                }
                Confirm(
                    title, warning, if (purge) "永久删除" else "移入回收站", ::close,
                    danger = true, entries = panel.entries, trash = state.page == Page.TRASH,
                    enabled = count > 0 && state.job == null && (state.page == Page.TRASH) == purge &&
                        (!purge || panel.entries.mayPurge()),
                ) { dispatch(Action.Do(if (purge) Op.PURGE else Op.TRASH, panel.entries)) }
            }
        }
    }
}
