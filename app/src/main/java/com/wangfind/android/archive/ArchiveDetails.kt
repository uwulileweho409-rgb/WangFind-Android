package com.wangfind.android.archive

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wangfind.android.ui.DensityTokens
import com.wangfind.android.ui.IconTokens
import com.wangfind.android.ui.SpacingTokens
import com.wangfind.android.ui.bytes
import com.wangfind.android.ui.dateText
import com.wangfind.android.ui.displayText
import com.wangfind.android.ui.extensionOffset
import com.wangfind.android.ui.visibleTerms
import java.util.Locale
import java.util.zip.ZipEntry

@Composable
private fun marked(text: String, query: String): AnnotatedString {
    val colors = MaterialTheme.colorScheme
    return buildAnnotatedString {
        append(text)
        if (query.isNotBlank()) {
            val style = SpanStyle(color = colors.onPrimaryContainer, background = colors.primaryContainer,
                fontWeight = FontWeight.SemiBold)
            for (term in visibleTerms(query)) {
                if (term.isEmpty()) continue
                var at = text.indexOf(term, ignoreCase = true)
                var count = 0
                while (at >= 0 && count++ < 8) {
                    addStyle(style, at, at + term.length)
                    at = text.indexOf(term, at + term.length, ignoreCase = true)
                }
            }
        }
    }
}

/** Keep a conventional extension visible even when the base name must be ellipsized. */
@Composable
internal fun ArchiveName(name: String, query: String, style: TextStyle, directory: Boolean = false) {
    val label = displayText(name)
    val suffix = if (directory) -1 else extensionOffset(label)
    val text = marked(label, query)
    if (suffix < 0) {
        Text(text, style = style, maxLines = 1, overflow = TextOverflow.Ellipsis)
    } else {
        Row(Modifier.fillMaxWidth()) {
            Text(text.subSequence(0, suffix), Modifier.weight(1f, fill = false), style = style,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(text.subSequence(suffix, label.length), style = style, maxLines = 1, softWrap = false)
        }
    }
}

@Composable
internal fun ArchiveLine(
    node: ArchiveNode, query: String, highlighted: Boolean, open: () -> Unit, details: () -> Unit
) {
    val style = DensityTokens.current
    val colors = MaterialTheme.colorScheme
    val directory = node.directory
    Row(
        Modifier.fillMaxWidth().heightIn(min = style.minimum)
            .background(if (highlighted) colors.secondaryContainer else Color.Transparent)
            .clickable(role = Role.Button, onClickLabel = if (directory) "打开文件夹" else "查看属性", onClick = open)
            .padding(start = SpacingTokens.lg, end = SpacingTokens.xs),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            if (directory) Icons.Default.Folder else Icons.Default.Description,
            contentDescription = if (directory) "文件夹" else null,
            tint = if (directory) colors.primary else colors.onSurfaceVariant,
            modifier = Modifier.size(IconTokens.action)
        )
        Column(Modifier.weight(1f).padding(horizontal = SpacingTokens.md, vertical = style.verticalPadding)) {
            ArchiveName(node.name, query, style.title, directory)
            if (query.isNotBlank() && node.parent.isNotEmpty()) {
                Text(marked(displayText(node.parent), query), style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            val detail = when {
                directory -> node.children.toString() + " 项 · " + bytes(node.size)
                node.modified > 0 -> bytes(node.size) + " · " + dateText(node.modified)
                else -> bytes(node.size)
            }
            Text(detail, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (directory) {
            IconButton(onClick = details) {
                Icon(Icons.Default.Info, "查看文件夹属性", tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(IconTokens.inline))
            }
        } else {
            Spacer(Modifier.width(SpacingTokens.md))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ArchiveDetails(
    node: ArchiveNode, name: String, archiveSize: Long, showLocation: Boolean,
    dismiss: () -> Unit, navigate: () -> Unit
) {
    val root = node.path.isEmpty()
    val entry = node.item
    ModalBottomSheet(
        onDismissRequest = dismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(
                start = SpacingTokens.gutter, end = SpacingTokens.gutter, bottom = SpacingTokens.xl
            ),
            verticalArrangement = Arrangement.spacedBy(SpacingTokens.md)
        ) {
            ArchiveName(if (root) name else node.name, "", MaterialTheme.typography.titleMedium, node.directory && !root)
            SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(SpacingTokens.sm)) {
                    if (root) Property("压缩包大小", bytes(archiveSize))
                    else Property("包内路径", displayText(node.path))
                    if (node.directory) Property("包含文件", node.files.toString() + " 个")
                    Property("展开大小", bytes(node.size))
                    if (node.packed >= 0) Property(if (node.directory) "文件压缩合计" else "压缩后", bytes(node.packed))
                    if (node.modified > 0) Property("修改时间", dateText(node.modified, detailed = true))
                    if (entry != null && !node.directory) {
                        Property("压缩方式", when (entry.method) {
                            ZipEntry.STORED -> "仅存储"
                            ZipEntry.DEFLATED -> "Deflate"
                            else -> "未知"
                        })
                        if (entry.crc >= 0) Property("CRC-32", String.format(Locale.ROOT, "%08X", entry.crc))
                    }
                }
            }
            if (!root && (showLocation || node.directory)) {
                Button(onClick = navigate, modifier = Modifier.fillMaxWidth().heightIn(min = SpacingTokens.touch)) {
                    Text(if (node.directory) "打开文件夹" else "定位到所在目录")
                }
            }
            TextButton(onClick = dismiss, modifier = Modifier.fillMaxWidth()) { Text("关闭") }
        }
    }
}

@Composable
private fun Property(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(SpacingTokens.sm)) {
        Text(label, Modifier.widthIn(min = 82.dp, max = 108.dp), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
    }
}
