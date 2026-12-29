package com.wangfind.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.wangfind.android.storage.InstalledSourceApp
import com.wangfind.android.storage.SourceRule
import com.wangfind.android.storage.SourceRuleStore
import com.wangfind.android.storage.SourceRules
import com.wangfind.android.storage.visibleSourceApps
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

private enum class SourcePage { LIST, EDIT, PICKER }

/** Only rule metadata is persisted. Selecting an app never opens its files. */
@Composable
internal fun SourceManagementDialog(close: () -> Unit, onChanged: () -> Unit, onRefresh: () -> Unit) {
    val app = LocalContext.current.applicationContext
    val store = remember(app) { SourceRuleStore(app) }
    SourceManagementContent(
        close = close, onChanged = onChanged,
        loadRules = store::load, saveRules = store::save,
        discoverApps = { visibleSourceApps(app) }, onRefresh = onRefresh,
    )
}

/**
 * Separate UI from I/O so the actual dialog can be exercised with synthetic rules.
 * A failed load is not an empty list: never allow saves to replace unreadable rules.
 */
@Composable
internal fun SourceManagementContent(
    close: () -> Unit,
    onChanged: () -> Unit,
    loadRules: () -> List<SourceRule>,
    saveRules: (List<SourceRule>) -> Unit,
    discoverApps: () -> List<InstalledSourceApp>,
    onRefresh: () -> Unit = onChanged,
) {
    val scope = rememberCoroutineScope()
    val changed by rememberUpdatedState(onChanged)
    val refresh by rememberUpdatedState(onRefresh)
    var rules by remember { mutableStateOf<List<SourceRule>?>(null) }
    var loadFailed by remember { mutableStateOf(false) }
    var loadAttempt by remember { mutableIntStateOf(0) }
    var page by remember { mutableStateOf(SourcePage.LIST) }
    var draft by remember { mutableStateOf(newSourceDraft()) }
    var confirmDelete by remember { mutableStateOf<SourceRule?>(null) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(loadAttempt) {
        loadFailed = false
        try {
            rules = withContext(Dispatchers.IO) { loadRules() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            loadFailed = true
        }
    }

    fun edit(value: SourceRule) {
        draft = value
        error = null
        notice = null
        page = SourcePage.EDIT
    }

    fun commit(next: List<SourceRule>) {
        if (rules == null || saving) return
        val normalized = try {
            SourceRules.validate(next)
        } catch (invalid: IllegalArgumentException) {
            error = invalid.message ?: "来源规则不符合要求，请检查名称、包名和目录。"
            return
        }
        saving = true
        error = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) { saveRules(normalized) }
                rules = normalized
                page = SourcePage.LIST
                confirmDelete = null
                notice = try {
                    changed()
                    "规则已保存，分类规则有变化时会更新已有索引。文件本身不会改变。"
                } catch (_: Exception) {
                    "规则已保存，但未能请求重新分类，请点击“重新分类已有文件”重试。"
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = "未能保存来源规则，请稍后重试。"
            } finally {
                saving = false
            }
        }
    }

    fun back() {
        if (saving || confirmDelete != null) return
        error = null
        when (page) {
            SourcePage.LIST -> close()
            SourcePage.EDIT -> page = SourcePage.LIST
            SourcePage.PICKER -> page = SourcePage.EDIT
        }
    }

    val title = when (page) {
        SourcePage.LIST -> "应用来源管理"
        SourcePage.EDIT -> if (rules.orEmpty().any { it.id == draft.id }) "编辑应用来源" else "添加应用来源"
        SourcePage.PICKER -> "选择已安装应用"
    }

    Dialog(
        onDismissRequest = ::back,
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false),
    ) {
        Surface(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                .widthIn(max = 620.dp).fillMaxWidth().fillMaxHeight(0.96f),
            shape = ShapeTokens.surface, tonalElevation = ElevationTokens.panel,
        ) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        title, Modifier.weight(1f).semantics { heading() },
                        style = MaterialTheme.typography.titleLarge,
                    )
                    TextButton(
                        modifier = Modifier.heightIn(min = 48.dp),
                        enabled = !saving, onClick = ::back,
                    ) { Text(if (page == SourcePage.LIST) "关闭" else "返回") }
                }
                HorizontalDivider()
                // Reset scroll position only when the user intentionally switches views.
                key(page) {
                    when (page) {
                        SourcePage.LIST -> LazyColumn(
                            modifier = Modifier.weight(1f).fillMaxWidth().testTag("source-rules-list"),
                            contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            item {
                                Text("自定义来源规则保存在本机。系统登记的写入应用优先，目录规则只是推测。规则不会读取应用私有文件或移动任何文件。若此前有可靠来源、但系统当前无法核实写入应用，望寻将保留原来源，可稍后刷新。")
                            }
                            when {
                                loadFailed -> item {
                                    Text("读取来源规则失败。为了保留已有设置，暂时不能修改。", color = MaterialTheme.colorScheme.error)
                                    OutlinedButton(
                                        onClick = { loadAttempt++ }, modifier = Modifier.fillMaxWidth(),
                                    ) { Text("重新读取") }
                                }
                                rules == null -> item { Busy("正在读取应用来源") }
                                else -> {
                                    val current = rules.orEmpty()
                                    item {
                                        Button(
                                            enabled = !saving && current.size < 100,
                                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("source-add"),
                                            onClick = { edit(newSourceDraft()) },
                                        ) { Text("添加来源") }
                                        if (current.size >= 100) Text("已达到 100 条规则上限。")
                                    }
                                    item {
                                        OutlinedButton(
                                            enabled = !saving, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                                .testTag("source-reclassify"),
                                            onClick = {
                                                refresh()
                                                notice = "已请求重新分类已有索引，可在设置页查看进度。"
                                            },
                                        ) { Text("重新分类已有文件") }
                                    }
                                    item {
                                        Text("自定义规则（${current.size}）", style = MaterialTheme.typography.titleMedium)
                                        Text("内置来源仍会自动识别。", style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        if (current.isEmpty()) Text("尚未添加自定义来源。")
                                    }
                                    notice?.let { message -> item { Text(message, color = MaterialTheme.colorScheme.primary) } }
                                    error?.let { message -> item { Text(message, color = MaterialTheme.colorScheme.error) } }
                                    items(current, key = { it.id }) { rule ->
                                        SourceRuleCard(rule, !saving, { edit(rule) }, {
                                            error = null
                                            confirmDelete = rule
                                        })
                                    }
                                }
                            }
                        }
                        SourcePage.EDIT -> {
                            val focus = LocalFocusManager.current
                            SourceRuleEditor(
                                modifier = Modifier.weight(1f),
                                draft = draft,
                                saving = saving, error = error,
                                onDraft = { draft = it; error = null },
                                chooseApp = { focus.clearFocus(); page = SourcePage.PICKER; error = null },
                                save = {
                                    focus.clearFocus()
                                    val current = rules ?: return@SourceRuleEditor
                                    val value = draft.copy(
                                        label = draft.label.trim(), packageName = draft.packageName.trim(),
                                        directory = draft.directory.trim(), icon = draft.icon.trim(),
                                    )
                                    val message = draftError(value)
                                    if (message != null) {
                                        error = message
                                    } else {
                                        val next = if (current.any { it.id == value.id }) {
                                            current.map { if (it.id == value.id) value else it }
                                        } else current + value
                                        commit(next)
                                    }
                                },
                            )
                        }
                        SourcePage.PICKER -> InstalledSourcePicker(
                            modifier = Modifier.weight(1f),
                            discoverApps = discoverApps,
                            onPick = { app ->
                                draft = draft.copy(
                                    label = displayText(app.label).take(80), packageName = app.packageName,
                                )
                                page = SourcePage.EDIT
                                error = null
                            },
                        )
                    }
                }
            }
        }
    }

    confirmDelete?.let { target ->
        AlertDialog(
            onDismissRequest = { if (!saving) confirmDelete = null },
            title = { Text("删除来源规则？") },
            text = {
                Column {
                    Text("删除“${displayText(target.label)}”的自定义规则。不会删除文件，已有分类将重新检查。")
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                Button(
                    enabled = !saving,
                    onClick = { rules?.let { commit(it.filterNot { rule -> rule.id == target.id }) } },
                ) { Text(if (saving) "正在保存" else "删除规则") }
            },
            dismissButton = { TextButton(enabled = !saving, onClick = { confirmDelete = null }) { Text("取消") } },
        )
    }
}

private fun newSourceDraft() = SourceRule(id = UUID.randomUUID().toString(), label = "")

private fun draftError(rule: SourceRule): String? = when {
    rule.label.isBlank() -> "请输入应用来源名称。"
    rule.label.length > 80 -> "来源名称不能超过 80 个字符。"
    rule.packageName.isBlank() && rule.directory.isBlank() -> "请至少填写包名或目录。"
    rule.packageName.length > 255 -> "包名不能超过 255 个字符。"
    rule.packageName.isNotBlank() && !rule.packageName.equals("android", ignoreCase = true) && !rule.packageName.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")) ->
        "包名格式不正确，例如 com.example.app。"
    rule.directory.length > 512 -> "目录不能超过 512 个字符。"
    rule.directory.trim('/').lowercase() in setOf("download", "downloads", "下载") ->
        "通用下载目录无法区分具体应用，请使用更具体的目录。"
    rule.icon.length > 32 -> "图标文字不能超过 32 个字符。"
    else -> null
}

@Composable
private fun SourceRuleCard(rule: SourceRule, enabled: Boolean, edit: () -> Unit, remove: () -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (rule.icon.isBlank()) Icon(Icons.Default.Apps, null)
                else Text(displayText(rule.icon), style = MaterialTheme.typography.titleMedium)
                Text(displayText(rule.label), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            }
            if (rule.packageName.isNotBlank()) {
                Text("包名：${displayText(rule.packageName)}", style = MaterialTheme.typography.bodyMedium)
                Text("匹配系统登记的写入应用", style = MaterialTheme.typography.bodySmall)
            }
            if (rule.directory.isNotBlank()) {
                Text("目录：${displayText(rule.directory)}", style = MaterialTheme.typography.bodyMedium)
                Text("根据目录推测来源", style = MaterialTheme.typography.bodySmall)
            }
            OutlinedButton(
                enabled = enabled, onClick = edit,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("source-edit-${rule.id}"),
            ) { Text("编辑") }
            TextButton(
                enabled = enabled, onClick = remove,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("source-delete-${rule.id}"),
            ) { Text("删除此规则") }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SourceRuleEditor(
    modifier: Modifier,
    draft: SourceRule,
    saving: Boolean,
    error: String?,
    onDraft: (SourceRule) -> Unit,
    chooseApp: () -> Unit,
    save: () -> Unit,
) {
    LazyColumn(
        modifier.fillMaxWidth().testTag("source-editor"),
        contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            OutlinedButton(
                enabled = !saving, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .testTag("source-pick-app"), onClick = chooseApp,
            ) { Text("从已安装应用选择") }
            Text("也可手动填写。应用列表仅展示 Android 允许望寻查询的应用。", style = MaterialTheme.typography.bodySmall)
        }
        item {
            OutlinedTextField(
                value = draft.label, onValueChange = { onDraft(draft.copy(label = it)) },
                enabled = !saving, modifier = Modifier.fillMaxWidth().testTag("source-label"),
                label = { Text("来源名称（必填）") },
            )
        }
        item {
            OutlinedTextField(
                value = draft.packageName, onValueChange = { onDraft(draft.copy(packageName = it)) },
                enabled = !saving, modifier = Modifier.fillMaxWidth().testTag("source-package"),
                singleLine = true,
                label = { Text("应用包名（可选）") },
                placeholder = { Text("com.example.app") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
            )
            Text("包名用于匹配系统登记的写入应用。", style = MaterialTheme.typography.bodySmall)
        }
        item {
            OutlinedTextField(
                value = draft.directory, onValueChange = { onDraft(draft.copy(directory = it)) },
                enabled = !saving, modifier = Modifier.fillMaxWidth().testTag("source-directory"),
                label = { Text("目录（可选）") },
                placeholder = { Text("Download/DeepSeek") },
                maxLines = 3,
            )
            Text("填写相对存储卷根目录的路径，如 Download/DeepSeek。不用填写 /storage/emulated/0；通用 Download 不能单独作为来源。",
                style = MaterialTheme.typography.bodySmall)
        }
        item {
            OutlinedTextField(
                value = draft.icon, onValueChange = { onDraft(draft.copy(icon = it)) },
                enabled = !saving, modifier = Modifier.fillMaxWidth().testTag("source-icon"),
                label = { Text("图标文字或表情（可选）") }, singleLine = true,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((emoji, label) in listOf(
                    "" to "默认", "📁" to "文件", "📄" to "文档",
                    "☁️" to "网盘", "🤖" to "AI", "💬" to "聊天", "🌐" to "网页",
                )) {
                    FilterChip(
                        selected = draft.icon == emoji, enabled = !saving,
                        onClick = { onDraft(draft.copy(icon = emoji)) },
                        label = { Text(if (emoji.isEmpty()) label else "$emoji $label") },
                    )
                }
            }
        }
        error?.let { item { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("source-validation")) } }
        item {
            Button(
                enabled = !saving, onClick = save,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("source-save"),
            ) { Text(if (saving) "正在保存" else "保存来源") }
        }
    }
}

@Composable
private fun InstalledSourcePicker(
    modifier: Modifier,
    discoverApps: () -> List<InstalledSourceApp>,
    onPick: (InstalledSourceApp) -> Unit,
) {
    var apps by remember { mutableStateOf<List<InstalledSourceApp>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    LaunchedEffect(attempt) {
        failed = false
        try {
            apps = withContext(Dispatchers.IO) { discoverApps() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        }
    }
    val list = remember(apps, query) {
        apps.orEmpty().filter { query.isBlank() || it.label.contains(query.trim(), ignoreCase = true) ||
            it.packageName.contains(query.trim(), ignoreCase = true) }
    }
    LazyColumn(
        modifier.fillMaxWidth().testTag("source-app-picker"),
        contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            Text("仅展示系统允许查询的可启动应用。若找不到，返回手动填写包名或目录即可。")
        }
        when {
            failed -> item {
                Text("系统应用列表读取失败。", color = MaterialTheme.colorScheme.error)
                OutlinedButton(onClick = { attempt++ }, modifier = Modifier.fillMaxWidth()) { Text("重试") }
            }
            apps == null -> item { Busy("正在读取已安装应用") }
            else -> {
                item {
                    OutlinedTextField(
                        value = query, onValueChange = { query = it },
                        label = { Text("搜索应用名称或包名") },
                        singleLine = true, modifier = Modifier.fillMaxWidth().testTag("source-app-search"),
                    )
                    if (list.isEmpty()) Text("未找到匹配应用，可返回手动填写。")
                }
                items(list, key = { it.packageName }) { app ->
                    Column(
                        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = { onPick(app) })
                            .heightIn(min = 56.dp).padding(horizontal = 8.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(displayText(app.label), style = MaterialTheme.typography.titleMedium)
                        Text(displayText(app.packageName), style = MaterialTheme.typography.bodySmall)
                    }
                    HorizontalDivider()
                }
            }
        }
    }
}


/** Raw labels, not their decorative glyphs, are passed to Filter.source. */
internal fun sourceFilterLabels(
    recognized: List<String>,
    selected: String,
    rules: List<SourceRule> = SourceRules.snapshot(),
): List<String> = (sources + rules.map { it.label } + recognized + selected)
    .filter { it.isNotBlank() && it != "全部" }.distinct()

/** If several rules intentionally share one label, use its first configured icon. */
internal fun sourceFilterIcons(rules: List<SourceRule> = SourceRules.snapshot()): Map<String, String> =
    buildMap {
        rules.forEach { rule ->
            if (rule.icon.isNotBlank() && !containsKey(rule.label)) put(rule.label, rule.icon)
        }
    }

@Composable
internal fun SourceChipLabel(label: String, icon: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(displayText(icon), Modifier.widthIn(max = 36.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(displayText(label), maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}
