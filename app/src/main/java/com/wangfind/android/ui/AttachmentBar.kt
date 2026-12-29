package com.wangfind.android.ui

import android.webkit.MimeTypeMap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import com.wangfind.android.model.Action
import com.wangfind.android.model.UiState

/** Describe the caller's formats. Only the model decides which files match. */
private fun attachmentTypes(types: List<String>): String {
    if (types.isEmpty() || "*/*" in types) return "不限类型"
    return types.map { type ->
        when (type) {
            "image/*" -> "图片"
            "video/*" -> "视频"
            "audio/*" -> "音频"
            "text/*" -> "文本"
            "application/pdf" -> "PDF"
            else -> MimeTypeMap.getSingleton().getExtensionFromMimeType(type)?.uppercase() ?: displayText(type)
        }
    }.distinct().joinToString("、")
}

/** Explicit confirmation for both single and multiple GET_CONTENT requests.
 * Cancelling the request remains available while the read-only URIs are prepared. */
@Composable
internal fun AttachmentBar(state: UiState, send: (Action) -> Unit) {
    val count = state.selected.size
    val padding = PaddingValues(horizontal = SpacingTokens.sm, vertical = SpacingTokens.xs)
    Row(
        Modifier.fillMaxWidth().padding(padding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(SpacingTokens.sm),
    ) {
        TextButton(
            onClick = { send(Action.CancelPicking) },
            contentPadding = padding,
            modifier = Modifier.heightIn(min = SpacingTokens.touch).testTag("attachment-cancel"),
        ) { Text("取消") }
        if (count == 0 && !state.pickerBusy) {
            val types = remember(state.pickerTypes) { attachmentTypes(state.pickerTypes) }
            val mode = if (state.canPickMany) "可多选" else "单选"
            Text(
                "$mode · 只读 · $types",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        } else {
            val ready = remember(state.items, state.selected, state.canPickMany) {
                count in 1..state.selectionLimit && (state.canPickMany || count == 1) &&
                    state.items.count { it.path in state.selected && it.canAttach() } == count
            }
            key(state.accessSession, state.selected) {
                Button(
                    onClick = { send(Action.FinishPicking) },
                    enabled = ready && !state.pickerBusy,
                    contentPadding = padding,
                    modifier = Modifier.weight(1f).heightIn(min = SpacingTokens.touch).testTag("attachment-confirm"),
                ) {
                    Text(when {
                        state.pickerBusy -> "正在准备文件…"
                        !ready -> "请重新选择"
                        else -> "完成选择（$count）"
                    })
                }
            }
        }
    }
}
