package com.wangfind.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import com.wangfind.android.WangFind
import com.wangfind.android.model.UiState
import com.wangfind.android.storage.SearchChoices
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Only explicit taps enter directories. Freeform path text is never a filesystem instruction. */
@Composable
internal fun PathChoices(state: UiState, initial: String, apply: (String) -> Unit) {
    val app = LocalContext.current.applicationContext as? WangFind
    var custom by remember { mutableStateOf(initial.isNotBlank()) }
    var word by remember { mutableStateOf(initial) }
    Row(horizontalArrangement = Arrangement.spacedBy(SpacingTokens.sm)) {
        FilterChip(!custom, { custom = false }, { Text("选择目录") })
        FilterChip(custom, { custom = true }, { Text("输入片段") })
    }
    if (custom) {
        CommandInput("路径包含", word, { word = it }, apply)
        CommandNote("例如 Download 也会匹配 MyDownloads。选择目录会补上结尾的斜杠。")
    } else if (app == null || state.roots.isEmpty()) {
        CommandNote("暂无已授权的存储位置，可先输入路径片段。")
    } else key(state.roots, state.showHidden, state.accessSession) {
        val source = remember { SearchChoices(app, state.roots, state.showHidden) }
        var folder by remember { mutableStateOf<String?>(null) }
        var filter by remember(folder) { mutableStateOf("") }
        var cursors by remember(folder, filter) { mutableStateOf<List<String>>(emptyList()) }
        var retry by remember { mutableIntStateOf(0) }
        key(folder, filter, cursors, retry) {
            val dir = folder
            var page by remember { mutableStateOf<SearchChoices.Page?>(null) }
            var error by remember { mutableStateOf<String?>(null) }
            var checking by remember { mutableStateOf(false) }
            val scope = rememberCoroutineScope()
            suspend fun read(work: suspend () -> Unit) {
                try {
                    work()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: SecurityException) {
                    error = "没有访问权限，请重新授权后选择。"
                } catch (_: IOException) {
                    error = "目录已变化或存储设备不可用。"
                }
            }
            LaunchedEffect(Unit) {
                if (filter.isNotEmpty()) delay(180)
                read { page = source.directories(dir, filter, cursors.lastOrNull()) }
            }
            val current = page
            if (dir != null) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Tool(Icons.Default.ArrowUpward, "上一级目录") { folder = current?.parent }
                    Text(displayText(dir), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                }
                Button(
                    modifier = Modifier.fillMaxWidth().testTag("wf-path-select"),
                    enabled = !checking && current != null && error == null,
                    onClick = {
                        if (!checking) {
                            checking = true
                            scope.launch {
                                read { apply(source.checked(dir).trimEnd('/') + "/") }
                                checking = false
                            }
                        }
                    },
                ) { Text("选择此目录及子目录") }
            }
            error?.let {
                Text(it, color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { retry++ }) { Text("重新读取") }
            }
            if (current == null && error == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (current != null && error == null) {
                if (current.items.isEmpty()) {
                    CommandNote(if (dir == null) "没有可用的存储位置" else "没有可选的子目录")
                }
                current.items.forEachIndexed { index, row ->
                    Row(
                        Modifier.fillMaxWidth().testTag("wf-path-row-$index")
                            .clickable(role = Role.Button, enabled = !checking) { folder = row.path }
                            .heightIn(min = SpacingTokens.touch),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(if (dir == null) Icons.Default.Storage else Icons.Default.Folder, null,
                            tint = MaterialTheme.colorScheme.primary)
                        Text(displayText(row.label), Modifier.weight(1f).padding(horizontal = SpacingTokens.md),
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Icon(Icons.Default.ChevronRight, null)
                    }
                }
                Row {
                    if (cursors.isNotEmpty()) TextButton(onClick = { cursors = cursors.dropLast(1) }) { Text("上一页") }
                    current.next?.let { next ->
                        TextButton(onClick = { cursors = cursors + next }) { Text("下一页") }
                    }
                }
            }
        }
        if (folder != null) OutlinedTextField(
            value = filter, onValueChange = { filter = it }, label = { Text("筛选当前层目录") },
            modifier = Modifier.fillMaxWidth(), singleLine = true,
        )
    }
}
