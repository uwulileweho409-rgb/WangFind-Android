package com.wangfind.android.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wangfind.android.model.Action
import com.wangfind.android.model.Filter
import com.wangfind.android.model.Page
import com.wangfind.android.model.UiState
import kotlin.math.roundToInt

@Composable
private fun Capacity(total: Long, free: Long) {
    val colors = MaterialTheme.colorScheme
    val available = free.coerceIn(0, total)
    val used = total - available
    val share = used.toDouble().div(total).toFloat().coerceIn(0f, 1f)
    val percentage = (share * 100).roundToInt()
    val title = "磁盘已用 ${bytes(used)}"
    val subtitle = "共 ${bytes(total)}，可用 ${bytes(available)}"
    val tint = if (share >= .95f) colors.error else colors.primary
    if (LocalDensity.current.fontScale >= 1.3f) {
        Column(Modifier.fillMaxWidth().padding(SpacingTokens.lg)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Row(verticalAlignment = Alignment.CenterVertically) {
                LinearProgressIndicator(progress = { share }, modifier = Modifier.weight(1f), color = tint)
                Spacer(Modifier.width(SpacingTokens.sm))
                Text("$percentage%", style = MaterialTheme.typography.labelMedium)
            }
            Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
        return
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(100.dp), contentAlignment = Alignment.Center) {
            Canvas(Modifier.fillMaxSize().padding(7.dp)) {
                val stroke = Stroke(width = 10.dp.toPx(), cap = StrokeCap.Round)
                drawArc(colors.surfaceContainerHighest, -90f, 360f, false, style = stroke)
                if (share > 0f) drawArc(
                    tint, -90f, share * 360f, false, style = stroke,
                )
            }
            Text("$percentage%", style = MaterialTheme.typography.titleMedium)
        }
        Spacer(Modifier.width(20.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(6.dp))
            Text(
                subtitle,
                style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SpaceLine(
    title: String,
    value: Long,
    denominator: Double,
    kind: String,
    volume: String? = null,
    open: () -> Unit,
) {
    val color = kindColor(kind)
    val fraction = if (denominator > 0) (value.toDouble() / denominator).coerceIn(0.0, 1.0).toFloat() else 0f
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = open)
            .heightIn(min = 60.dp).padding(horizontal = 18.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(kindIcon(kind), null, tint = color)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            if (volume != null) {
                val folder = title.substringAfterLast('/')
                val location = if (folder.isEmpty()) volume else "$volume · $folder"
                Text(
                    displayText(location), maxLines = 2, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelLarge,
                )
            }
            if (LocalDensity.current.fontScale >= 1.3f && kind == "文件夹") {
                Text(
                    displayText(title), maxLines = 3,
                    overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium,
                )
                Text(bytes(value), style = MaterialTheme.typography.labelMedium)
            } else {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        displayText(title), Modifier.weight(1f),
                        maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium,
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(bytes(value), style = MaterialTheme.typography.labelMedium)
                }
            }
            Spacer(Modifier.height(6.dp))
            Box(
                Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            ) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(fraction).background(color))
            }
        }
        Spacer(Modifier.width(6.dp))
        Icon(Icons.Default.ChevronRight, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.outline)
    }
}

@Composable
internal fun StoragePage(state: UiState, send: (Action) -> Unit) {
    if (!state.error.isNullOrBlank()) return
    val usage = state.usage
    if (usage.total > 0) {
        Capacity(usage.total, usage.free)
    } else if (!state.loading) {
        Hint("暂时无法获取存储容量。授权后可刷新。")
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val cell = Modifier.weight(1f)
        val symbols = LocalDensity.current.fontScale < 1.3f
        val padding = PaddingValues(horizontal = SpacingTokens.sm, vertical = SpacingTokens.xs)
        FilledTonalButton(
            modifier = cell, contentPadding = padding, onClick = { send(Action.Search("size:>100MB")) },
        ) {
            if (symbols) {
                Icon(Icons.Default.DataUsage, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
            }
            Text(AnnotatedString("大文件"))
        }
        if (!state.picking) {
            OutlinedButton(
                modifier = cell, contentPadding = padding, onClick = { send(Action.Go(Page.DUPLICATES)) },
            ) {
                if (symbols) {
                    Icon(Icons.Default.ContentCopy, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                }
                Text(AnnotatedString("重复文件"))
            }
        }
    }
    HorizontalDivider(Modifier.padding(horizontal = 18.dp))
    val groups = remember(usage.kinds) { usage.kinds.entries.sortedByDescending { it.value } }
    // Disk totals come from StatFs. Categories only cover indexed non-hidden, completed files.
    val totalIndexed = groups.fold(0L) { sum, item ->
        sum + item.value.coerceIn(0L, Long.MAX_VALUE - sum)
    }
    val caption = if (groups.isEmpty() && state.loading) null else {
        "已索引合计 ${bytes(totalIndexed)}，共 ${usage.count} 项。条形按索引合计计算，不含隐藏、待确认和无权访问的文件。"
    }
    Section("分类占用", caption)
    if (groups.isEmpty() && !state.loading) Hint("尚无可统计的记录，请先完成索引。")
    groups.forEach { (name, size) ->
        SpaceLine(name, size, totalIndexed.toDouble(), name) {
            send(Action.Search(""))
            send(Action.ApplyFilter(Filter(kind = name)))
        }
    }
    if (usage.folders.isNotEmpty()) {
        Section("文件夹占用", "条形以最大文件夹为准。上级目录已包含下级文件。")
        val biggest = usage.folders.maxOf { it.second }.toDouble()
        usage.folders.sortedByDescending { it.second }.forEach { (path, size) ->
            val root = if (state.roots.size > 1) state.roots.keys.filter {
                path == it || path.startsWith(it.trimEnd('/') + "/")
            }.maxByOrNull { it.length } else null
            val volume = root?.let { state.roots[it] }?.takeIf { label ->
                label.isNotBlank() && state.roots.values.count { it == label } == 1
            } ?: root
            SpaceLine(path, size, biggest, "文件夹", volume) { send(Action.Browse(path)) }
        }
    }
    Spacer(Modifier.height(18.dp))
}
