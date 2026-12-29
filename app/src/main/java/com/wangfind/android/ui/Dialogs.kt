package com.wangfind.android.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import com.wangfind.android.model.Action
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Op

@Composable
private fun Dismiss(close: () -> Unit) {
    TextButton(onClick = close) { Text("取消") }
}

@Composable
internal fun Confirm(
    title: String,
    message: String,
    accept: String,
    close: () -> Unit,
    danger: Boolean = false,
    entries: List<Entry> = emptyList(),
    trash: Boolean = false,
    enabled: Boolean = true,
    confirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = close,
        title = { Text(title) },
        text = {
            LazyColumn(Modifier.heightIn(max = 310.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item { Text(message) }
                items(entries) { file ->
                    Column {
                        Text(displayText(file.name), style = MaterialTheme.typography.titleSmall)
                        Text(
                            displayText(if (trash) file.evidence else file.path),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = confirm, enabled = enabled,
                colors = if (danger) ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ) else ButtonDefaults.buttonColors(),
            ) { Text(accept) }
        },
        dismissButton = { Dismiss(close) },
    )
}

internal fun Panel.Name.initialName(): String {
    val file = entries.firstOrNull() ?: return ""
    val base = if (file.dir) file.name else baseName(file.name)
    return when (kind) {
        Naming.RENAME -> file.name
        Naming.BATCH -> ""
        Naming.ZIP -> when {
            entries.size > 1 -> "归档.zip"
            file.name.endsWith(".zip", ignoreCase = true) -> "${base}_压缩.zip"
            else -> "$base.zip"
        }
        Naming.UNZIP -> base
        else -> ""
    }
}

internal fun Panel.Name.toAction(raw: String): Action {
    val name = if (kind == Naming.ZIP && !raw.endsWith(".zip", ignoreCase = true)) "$raw.zip" else raw
    return when (kind) {
        Naming.DIRECTORY, Naming.FILE -> Action.Create(name, directory = kind == Naming.DIRECTORY, target = target)
        Naming.RENAME -> Action.Do(Op.RENAME, entries, name)
        Naming.BATCH -> Action.Do(Op.BATCH_RENAME, entries, name)
        Naming.ZIP -> Action.Do(Op.ZIP, entries, name)
        Naming.UNZIP -> Action.Do(Op.UNZIP, entries, name)
    }
}

@Composable
internal fun NameDialog(panel: Panel.Name, close: () -> Unit, dispatch: (Action) -> Unit, enabled: Boolean) {
    val current = panel.initialName()
    val protectExt = panel.kind == Naming.ZIP ||
        panel.kind == Naming.RENAME && panel.entries.firstOrNull()?.dir == false
    val extent = if (protectExt) baseName(current).length else current.length
    var field by remember { mutableStateOf(TextFieldValue(current, TextRange(0, extent))) }
    val raw = field.text
    val result = panel.toAction(raw)
    val finalName = when (result) {
        is Action.Create -> result.name
        is Action.Do -> result.name
        else -> raw
    }
    val error = nameError(raw) ?: nameError(finalName)
    val ready = enabled && error == null && (panel.kind != Naming.RENAME || current != raw)
    val deleteExtension = panel.kind == Naming.RENAME && protectExt &&
        current.substringAfterLast('.', "") != raw.substringAfterLast('.', "")
    val focus = remember { FocusRequester() }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(panel.kind.heading) },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = field, onValueChange = { field = it },
                    singleLine = true,
                    isError = raw.isNotEmpty() && error != null,
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                    label = { Text(if (panel.kind == Naming.BATCH) "文件名前缀" else "名称") },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                )
                if (error != null && raw.isNotEmpty()) {
                    Text(error, color = MaterialTheme.colorScheme.error)
                }
                when {
                    panel.kind == Naming.BATCH ->
                        Text("共 ${panel.entries.size} 项，将按当前顺序加上序号，文件保留原扩展名。")
                    panel.kind == Naming.ZIP ->
                        Text("压缩包将保存到第一项所在的目录。名称会自动补全 .zip。")
                    panel.kind == Naming.UNZIP ->
                        Text("将在压缩包所在的目录中新建文件夹。")
                    deleteExtension ->
                        Text("更改扩展名可能导致其他应用无法打开此文件。", color = MaterialTheme.colorScheme.error)
                }
                if (raw.startsWith('.')) Text("以点开头的名称会被视为隐藏项目。")
            }
            LaunchedEffect(Unit) { focus.requestFocus() }
        },
        confirmButton = { Button(onClick = { dispatch(result) }, enabled = ready) { Text("确定") } },
        dismissButton = { Dismiss(close) },
    )
}

@Composable
internal fun IgnoreDialog(current: List<String>, close: () -> Unit, apply: (List<String>) -> Unit) {
    var raw by remember { mutableStateOf(current.joinToString("\n")) }
    val rules = raw.lineSequence().map { it.trim() }.filter(String::isNotBlank).distinct().toList()
    val validation = when {
        rules.size > 100 -> "最多添加 100 条规则"
        rules.any { it.length > 512 } -> "每条规则不能超过 512 个字符"
        else -> null
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("忽略规则") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("每行一个目录或文件名模式，如 *.tmp。忽略不会删除文件。取消忽略后，已有文件记为历史。")
                OutlinedTextField(
                    value = raw, onValueChange = { raw = it },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 3, maxLines = 7, label = { Text("目录或文件名模式") },
                )
                Text("已填写 ${rules.size} 条规则", style = MaterialTheme.typography.bodySmall)
                if (validation != null) Text(validation, color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = { Button(onClick = { apply(rules) }, enabled = validation == null) { Text("保存") } },
        dismissButton = { Dismiss(close) },
    )
}
