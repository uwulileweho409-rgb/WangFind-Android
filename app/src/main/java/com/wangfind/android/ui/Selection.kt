package com.wangfind.android.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.Deselect
import androidx.compose.material.icons.filled.FlipToFront
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.wangfind.android.model.Action
import com.wangfind.android.model.MAX_ATTACHMENTS
import com.wangfind.android.model.UiState

internal val UiState.selectionLimit: Int
    get() = if (picking) MAX_ATTACHMENTS else MAX_SELECTION

internal fun UiState.requiresRangeChoice(): Boolean = more || items.size > selectionLimit

@Composable
internal fun SelectionOptions(state: UiState, send: (Action) -> Unit) {
    val eligible = remember(state.items, state.picking) { actionablePaths(state.items, state.picking) }
    val inverted = remember(eligible, state.selected) { eligible - state.selected }
    val loaded = state.items.size
    val chosen = state.selected.size
    val scope = if (state.more) "还有未加载项目" else "已加载当前列表"
    Section("选择范围", "已选 $chosen 项，已加载 $loaded 项。$scope。")
    if (eligible.size != loaded) {
        Hint(if (state.picking) "仅可选择已完成且符合接收应用类型要求的文件。" else "已排除写入状态待确认的文件。")
    }
    if (eligible.size in 1..state.selectionLimit) {
        Option(Icons.Default.SelectAll, "选择已加载的 ${eligible.size} 项") { send(Action.Select(eligible)) }
    }
    if (inverted.size <= state.selectionLimit && (inverted.isNotEmpty() || chosen > 0)) {
        Option(Icons.Default.Deselect, "反选已加载项目", "反选后将选中 ${inverted.size} 项") {
            send(Action.Select(inverted))
        }
    }
    if (state.more) {
        Section("跨页选择", "沿用当前目录和筛选条件。加载过程中可以取消。")
        Option(Icons.Default.Checklist, "跨页选择所有可选项") { send(Action.SelectAll(invert = false)) }
        if (chosen > 0) {
            Option(Icons.Default.FlipToFront, "跨页反选") { send(Action.SelectAll(invert = true)) }
        }
    }
    Hint("一次最多选择 ${state.selectionLimit} 项。超过上限会保留原选择，请缩小范围后再试。")
}

@Composable
internal fun SelectionProgress(state: UiState, cancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = cancel,
        title = { Text("正在加载选择范围") },
        text = {
            Column {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Spacer(Modifier.height(SpacingTokens.lg))
                Text(
                    "当前已加载 ${state.items.size} 项，原选择 ${state.selected.size} 项。",
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.height(SpacingTokens.sm))
                Text("一次最多选择 ${state.selectionLimit} 项。完成后请核对实际数量。")
            }
        },
        confirmButton = { TextButton(onClick = cancel) { Text("取消加载") } },
    )
}

@Composable
internal fun SelectionLimit(limit: Int, close: () -> Unit) {
    AlertDialog(
        onDismissRequest = close,
        title = { Text("已达到选择上限") },
        text = { Text("一次最多选择 $limit 项，原有选择已保留。请减小范围或分批处理。") },
        confirmButton = { TextButton(onClick = close) { Text("知道了") } },
    )
}
