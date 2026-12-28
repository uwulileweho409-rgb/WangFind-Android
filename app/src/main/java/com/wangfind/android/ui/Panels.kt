package com.wangfind.android.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.NoteAdd
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.wangfind.android.model.Action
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
    data object Filters : Panel
    data object Size : Panel
    data object Roots : Panel
    data object Trail : Panel
    data object View : Panel
    data object Selection : Panel
    data object SelectionLimit : Panel
    data object Order : Panel
    data object New : Panel
    data object Rules : Panel
    data object Rebuild : Panel
    data object ClearHistory : Panel
    data class Menu(val entries: List<Entry>) : Panel
    data class Details(val item: Entry) : Panel
    data class Name(val kind: Naming, val entries: List<Entry> = emptyList()) : Panel
    data class Remove(val entries: List<Entry>, val purge: Boolean) : Panel
    data class Move(val path: String, val count: Int) : Panel {
        // An empty directory can be temporarily loading again during a background scan.
        // Keep the user's question, but never send a move while the destination is pending.
        fun currentFor(state: UiState): Boolean = state.directoryInScope && !state.picking &&
            state.path == path && count > 0 && state.clipboard == count && state.cut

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
    fun close() = set(null)
    fun dispatch(action: Action) {
        close()
        if (action is Action.Do && action.entries.size == 1) {
            // Forward current scanner metadata after checking that the displayed file is unchanged.
            val target = action.entries.single()
            val current = state.items.firstOrNull { it.path == target.path } ?: return
            onAction(if (current === target) action else action.copy(entries = listOf(current)))
        } else onAction(action)
    }
    if (remember(panel, state.items) { panel.hasChangedTargets(state.items) }) {
        AlertDialog(
            onDismissRequest = ::close,
            title = { Text("文件状态已变化") },
            text = { Text("文件已变更或不在当前列表中。请核对后重新选择。") },
            confirmButton = { TextButton(onClick = ::close) { Text("返回列表") } },
        )
        return
    }
    key(panel) {
        when (panel) {
            Panel.Filters -> Sheet(::close) {
                DateFilters(state.filter, state.page == Page.SEARCH) { dispatch(Action.ApplyFilter(it)) }
            }
            Panel.Size -> Sheet(::close) {
                SizeOptions(SizeQuery(state.query)) { dispatch(Action.Search(it)) }
            }
            Panel.Trail -> TrailPicker(state, ::close, ::dispatch)
            Panel.Roots -> Sheet(::close) {
                Section("存储位置")
                state.roots.forEach { (path, name) ->
                    Option(Icons.Default.Storage, name, displayText(path)) { dispatch(Action.Browse(path)) }
                }
            }
            Panel.View -> Sheet(::close) { ViewOptions(state, ::dispatch) { set(Panel.Selection) } }
            Panel.Selection -> Sheet(::close) { SelectionOptions(state, ::dispatch) }
            Panel.SelectionLimit -> SelectionLimit(::close)
            Panel.Order -> Sheet(::close) {
                Section("排序方式")
                Sort.entries.forEach { order ->
                    val current = order == state.sort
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
            Panel.New -> Sheet(::close) {
                Section("新建或导入", displayText(state.path))
                Option(Icons.Default.CreateNewFolder, "新建文件夹") { set(Panel.Name(Naming.DIRECTORY)) }
                Option(Icons.AutoMirrored.Filled.NoteAdd, "新建文件") { set(Panel.Name(Naming.FILE)) }
                Option(Icons.Default.FileDownload, "从系统文件选择器导入") { dispatch(Action.Import) }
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
            Panel.Rules -> IgnoreDialog(state.ignored, ::close) { dispatch(Action.Ignore(it)) }
            is Panel.Menu -> Sheet(::close) {
                ItemMenu(panel.entries, state, ::dispatch, set)
            }
            is Panel.Details -> Sheet(::close) {
                Properties(panel.item, state.page) { op -> dispatch(Action.Do(op, listOf(panel.item))) }
            }
            is Panel.Name -> NameDialog(panel, ::close, ::dispatch)
            is Panel.Move -> {
                val valid = panel.canConfirm(state)
                Confirm(
                    "移动 ${panel.count} 项？",
                    "目标文件夹\n${displayText(panel.path)}\n\n移动成功后，原位置将不再保留这些项目。跨存储移动会将原件放入原存储的回收站。",
                    "移动", ::close, enabled = valid,
                ) { if (valid) dispatch(Action.Paste) }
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
