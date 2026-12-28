package com.wangfind.android.preview

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wangfind.android.ops.ArchiveItem
import com.wangfind.android.ui.bytes
import com.wangfind.android.ui.displayText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

@Composable
internal fun ArchivePane(archive: Preview.Archive) {
    var folder by remember { mutableStateOf("") }
    var input by remember { mutableStateOf("") }
    var details by remember { mutableStateOf<ArchiveItem?>(null) }
    val focus = LocalFocusManager.current
    val keyword = input.trim()
    fun enter(next: String) {
        focus.clearFocus()
        folder = next
        input = ""
        details = null
    }
    BackHandler(enabled = details == null && (input.isNotEmpty() || folder.isNotEmpty())) {
        if (input.isNotEmpty()) enter(folder) else enter(parentFolder(folder))
    }
    val rows = key(folder, keyword) {
        val result by produceState<List<ArchiveItem>?>(null) {
            if (keyword.isNotEmpty()) delay(100)
            value = withContext(Dispatchers.Default) {
                val job = currentCoroutineContext()
                archiveRows(archive.items, folder, keyword) { job.ensureActive() }
            }
        }
        result
    }

    Column(Modifier.fillMaxSize()) {
        OutlinedTextField(
            value = input, onValueChange = { input = it.take(128) },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            placeholder = { Text("搜索压缩包内的名称和路径", maxLines = 1, overflow = TextOverflow.Ellipsis) },
            leadingIcon = { Icon(Icons.Default.Search, "搜索压缩包") },
            trailingIcon = if (input.isNotEmpty()) {
                { IconButton(onClick = { enter(folder) }) { Icon(Icons.Default.Close, "清除搜索") } }
            } else null,
            shape = MaterialTheme.shapes.large,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
            singleLine = true
        )
        if (keyword.isBlank()) {
            FolderTrail(folder) { enter(it) }
        } else {
            Text(
                if (rows == null) "正在搜索…" else "全部目录 · " + rows.size + " 个结果",
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelLarge
            )
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
            when {
                rows == null -> CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 3.dp)
                rows.isEmpty() -> Text(
                    when {
                        archive.truncated -> "已加载的条目中没有匹配项"
                        keyword.isEmpty() -> "这个目录是空的"
                        else -> "没有符合条件的文件"
                    },
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                else -> LazyColumn(Modifier.fillMaxSize()) {
                    items(rows, key = { it.path }) { entry ->
                        val name = entry.path.removeSuffix("/").substringAfterLast('/')
                        val parent = parentFolder(entry.path)
                        val subtitle = if (keyword.isNotEmpty() && parent.isNotEmpty()) parent
                            else if (entry.directory) "文件夹" else bytes(entry.size)
                        ListItem(
                            modifier = Modifier.clickable(role = Role.Button) {
                                if (entry.directory) enter(entry.path)
                                else {
                                    focus.clearFocus()
                                    details = entry
                                }
                            },
                            leadingContent = {
                                Icon(
                                    if (entry.directory) Icons.Default.Folder else Icons.AutoMirrored.Filled.InsertDriveFile,
                                    null, tint = if (entry.directory) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.tertiary
                                )
                            },
                            headlineContent = {
                                Text(highlight(name, keyword), maxLines = 2, overflow = TextOverflow.Ellipsis)
                            },
                            supportingContent = {
                                Text(highlight(subtitle, keyword), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            },
                            trailingContent = {
                                Icon(
                                    if (entry.directory) Icons.Default.ChevronRight else Icons.Default.Info,
                                    if (entry.directory) "进入文件夹" else "查看详情",
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        )
                    }
                }
            }
        }
    }
    details?.let { item ->
        AlertDialog(
            onDismissRequest = { details = null },
            title = { Text("压缩包内文件") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SelectionContainer { Text(displayText(item.path)) }
                    Spacer(Modifier.height(12.dp))
                    Text("解压后大小 " + bytes(item.size), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = {
                TextButton(onClick = { enter(parentFolder(item.path)) }) { Text("所在目录") }
            },
            dismissButton = { TextButton(onClick = { details = null }) { Text("关闭") } }
        )
    }
}

@Composable
private fun FolderTrail(folder: String, enter: (String) -> Unit) {
    val scroll = rememberScrollState()
    val trail = remember(folder) {
        buildList {
            var path = ""
            add("压缩包" to path)
            for (segment in folder.split('/')) {
                if (segment.isEmpty()) continue
                path += segment + "/"
                add(displayText(segment) to path)
            }
        }
    }
    LaunchedEffect(folder) { scroll.scrollTo(scroll.maxValue) }
    Row(Modifier.horizontalScroll(scroll).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        trail.forEachIndexed { index, (label, full) ->
            if (index > 0) Icon(Icons.Default.ChevronRight, null, Modifier.size(16.dp))
            if (full == folder) {
                Text(
                    label, Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    style = MaterialTheme.typography.titleSmall, maxLines = 1
                )
            } else TextButton(onClick = { enter(full) }) { Text(label, maxLines = 1) }
        }
    }
}

@Composable
private fun highlight(raw: String, keyword: String): AnnotatedString {
    val value = displayText(raw)
    val index = if (keyword.isBlank()) -1 else value.indexOf(keyword, ignoreCase = true)
    if (index < 0) return AnnotatedString(value)
    val color = MaterialTheme.colorScheme.primaryContainer
    val text = MaterialTheme.colorScheme.onPrimaryContainer
    return buildAnnotatedString {
        append(value)
        addStyle(SpanStyle(color = text, background = color, fontWeight = FontWeight.SemiBold),
            index, index + keyword.length)
    }
}
