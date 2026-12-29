package com.wangfind.android.jobs

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wangfind.android.MainModel
import com.wangfind.android.Overlay
import com.wangfind.android.model.Action
import com.wangfind.android.model.Page
import com.wangfind.android.model.UiState
import com.wangfind.android.ui.Confirm
import com.wangfind.android.ui.Hint
import com.wangfind.android.ui.Section
import com.wangfind.android.ui.SpacingTokens
import com.wangfind.android.ui.TargetChangeFeedback
import com.wangfind.android.ui.Tool
import com.wangfind.android.ui.WangFindApp
import com.wangfind.android.ui.WangFindTheme
import com.wangfind.android.ui.displayText
import java.io.File

@Composable
internal fun Workspace(state: UiState, overlay: Overlay, model: MainModel) {
    WangFindTheme(state.theme, state.density) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val second = state.granted && overlay.dual && state.page == Page.FILES && !state.picking
            val sideBySide = maxWidth >= 720.dp || maxWidth >= 600.dp && maxWidth > maxHeight
            when {
                !second -> WangFindApp(state) { model.actFrom(state.accessSession, it, state) }
                sideBySide -> Row(Modifier.fillMaxSize()) {
                    Box(Modifier.weight(1.1f)) { WangFindApp(state) { model.actFrom(state.accessSession, it, state) } }
                    VerticalDivider()
                    Box(Modifier.weight(1f)) { OtherPane(state, overlay, model) }
                }
                else -> Column(Modifier.fillMaxSize()) {
                    Box(Modifier.weight(1.8f)) { WangFindApp(state) { model.actFrom(state.accessSession, it, state) } }
                    HorizontalDivider()
                    Box(Modifier.weight(1f)) { OtherPane(state, overlay, model) }
                }
            }
            if (state.granted && !state.picking) {
                val collision by model.tasks.collision.collectAsStateWithLifecycle()
                val result = overlay.result
                if (result != null && !result.failed && result.size == null) {
                    val host = remember { SnackbarHostState() }
                    LaunchedEffect(result) {
                        val action = when {
                            result.recover.isNotEmpty() -> "撤销"
                            result.location != null -> "定位"
                            else -> null
                        }
                        val clicked = host.showSnackbar(
                            message = result.message, actionLabel = action,
                            withDismissAction = true, duration = SnackbarDuration.Long
                        )
                        if (clicked == SnackbarResult.ActionPerformed) model.showResult(result) else model.dismissResult(result)
                    }
                    SnackbarHost(host, Modifier.align(Alignment.BottomCenter)
                        .windowInsetsPadding(WindowInsets.safeDrawing).padding(bottom = 84.dp))
                }
                when {
                    collision != null -> {
                        val shown = requireNotNull(collision)
                        ResolveCollision(shown) { model.tasks.resolve(shown, it) }
                    }
                    result != null && (result.failed || result.size != null) -> ResultDialog(result, model)
                    overlay.tasks -> TaskList(model)
                }
            }
        }
    }
}

@Composable
private fun ResultDialog(result: OpResult, model: MainModel) {
    AlertDialog(
        onDismissRequest = { model.dismissResult(result) },
        title = { Text(if (result.failed) "任务未全部完成" else "文件夹占用") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(result.size?.let { formatBytes(it) + "  （$it 字节）" } ?: result.message)
                if (result.recover.isNotEmpty()) {
                    Spacer(Modifier.height(SpacingTokens.sm))
                    Text("其中 ${result.recover.size} 项已进入回收站，可随时还原。")
                }
            }
        },
        confirmButton = { TextButton(onClick = { model.dismissResult(result) }) { Text("知道了") } },
        dismissButton = {
            if (result.failed) TextButton(onClick = {
                if (model.dismissResult(result)) model.act(Action.Tasks)
            }) { Text("查看任务") }
        }
    )
}

@Composable
private fun ResolveCollision(conflict: Collision, resolve: (String?) -> Unit) {
    var revised by rememberSaveable(conflict) { mutableStateOf(conflict.name) }
    val valid = revised.isNotBlank() && revised != conflict.name && revised !in setOf(".", "..") &&
        revised.none { it == '/' || it == '\\' || it.isISOControl() } && revised.toByteArray().size <= 255
    AlertDialog(
        onDismissRequest = { resolve(null) },
        title = { Text("已有同名项目") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("“${displayText(conflict.name)}”已存在，未覆盖原文件。")
                if (conflict.canRename) {
                    Spacer(Modifier.height(SpacingTokens.lg))
                    OutlinedTextField(
                        value = revised, onValueChange = { revised = it }, singleLine = true,
                        label = { Text("为新项目换名") }, modifier = Modifier.fillMaxWidth()
                    )
                } else Text("请取消后重新选择名称。")
            }
        },
        confirmButton = {
            if (conflict.canRename) Button(onClick = { resolve(revised) }, enabled = valid) { Text("改名继续") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = { resolve(null) }) { Text("停止") }
                if (conflict.canSkip) TextButton(onClick = { resolve("") }) { Text("跳过此项") }
            }
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TaskList(model: MainModel) {
    val tasks by model.tasks.rows.collectAsStateWithLifecycle()
    // Capture the ticket displayed by this composition, never read a later failure on click.
    val retry = model.tasks.retry.collectAsStateWithLifecycle().value
    ModalBottomSheet(
        onDismissRequest = model::closeTasks,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        LazyColumn(Modifier.fillMaxWidth().navigationBarsPadding()) {
            item {
                Section("文件任务", "按提交顺序执行，退出进程后不会自动重放") {
                    if (tasks.any { !it.running }) {
                        TextButton(onClick = model.tasks::clearCompleted) { Text("清除记录") }
                    }
                    Tool(Icons.Default.Close, "关闭任务列表", model::closeTasks)
                }
            }
            if (retry != null) item(key = "retry-${retry.id}") {
                TextButton(
                    onClick = { model.act(Action.Retry(retry.id)) },
                    modifier = Modifier.padding(horizontal = SpacingTokens.sm),
                ) {
                    Text("重试未完成的${retry.command.title}操作")
                }
            }
            if (tasks.isEmpty()) item { Hint("当前没有文件任务") }
            items(tasks, key = { it.id }) { task ->
                ListItem(
                    headlineContent = { Text(task.title) },
                    supportingContent = { Text(task.status) },
                    trailingContent = {
                        if (task.running) TextButton(onClick = { model.tasks.cancel(task.id) }) { Text("停止") }
                    }
                )
            }
            item { Spacer(Modifier.height(SpacingTokens.page)) }
        }
    }
}

@Composable
internal fun AlternatePasteControls(
    state: UiState, pane: Overlay,
    propose: (Action.Paste) -> AlternatePaste?, paste: (AlternatePaste) -> Unit
) {
    val available = AlternatePaste.available(state, pane)
    val request = Action.Paste(state, pane.alternate, pane.directoryTarget)
    // Keep the previous target for one comparison, never for a new clipboard or folder.
    var pending by remember(state.accessSession, request.path, request.clipboardRevision,
        request.count, request.cut) { mutableStateOf<AlternatePaste?>(null) }
    val move = pending
    if (move != null && move.request == request) {
        key(move) {
            fun close() { if (pending === move) pending = null }
            DisposableEffect(Unit) { onDispose { close() } }
            Confirm(
                "移动 ${move.entries.size} 项？",
                "目标文件夹\n${displayText(move.request.path)}\n\n移动成功后，原位置将不再保留这些项目。跨存储移动会将原件放入原存储的回收站。",
                "移动", ::close, enabled = available, entries = move.entries
            ) {
                if (pending === move) {
                    close()
                    paste(move)
                }
            }
        }
    } else {
        if (move != null) SideEffect { pending = null }
        if (pane.error == null) {
            TargetChangeFeedback(move?.request?.target, pane.directoryTarget, state.accessSession)
        }
    }
    if (state.clipboard > 0 && pane.error == null && !pane.loading && pane.directoryTarget == null) {
        Hint("无法确认目标文件夹，请重新选择")
    } else if (state.clipboard > 0) key(request) {
        Button(
            enabled = available,
            onClick = {
                val proposal = propose(request)
                if (proposal != null) {
                    if (request.cut) pending = proposal else paste(proposal)
                }
            }, modifier = Modifier.fillMaxWidth()
                .padding(horizontal = SpacingTokens.md, vertical = SpacingTokens.xs)
        ) {
            Text(if (state.cut) "移动 ${state.clipboard} 项到此处" else "复制 ${state.clipboard} 项到此处")
        }
    }
}

@Composable
private fun OtherPane(state: UiState, pane: Overlay, model: MainModel) {
    val path = pane.alternate
    val parent = File(path).parent
    val hideFiles = pane.error != null || pane.loading && pane.neighbors.isEmpty()
    val scale = LocalDensity.current.fontScale
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = SpacingTokens.xs),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (parent != null && path !in state.roots) {
                    Tool(Icons.Default.ArrowUpward, "目标窗口上一级") { model.navigateOther(parent) }
                }
                Text(displayText(state.roots[path] ?: File(path).name), Modifier.weight(1f),
                    maxLines = if (scale > 1.3f) 1 else 2, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleSmall)
                Tool(Icons.Default.SwapHoriz, "交换两个窗口", model::swap)
                Tool(Icons.Default.Close, "关闭双窗口", model::closeDual)
            }
            LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                item {
                    Text(displayText(path), Modifier.padding(horizontal = SpacingTokens.lg),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (state.roots.size > 1) Row(Modifier.horizontalScroll(rememberScrollState())) {
                        for ((root, title) in state.roots) {
                            TextButton(onClick = { model.navigateOther(root) }) { Text(title) }
                        }
                    }
                }
                if (pane.loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                if (pane.error != null) item {
                    Hint(pane.error)
                    TextButton(onClick = { model.loadOther() }) { Text("重试") }
                }
                if (!hideFiles) {
                    if (pane.neighbors.isEmpty()) item { Hint("此文件夹为空") }
                    items(pane.neighbors, key = { it.path }) { file ->
                        Row(Modifier.fillMaxWidth().clickable(
                            role = Role.Button, onClickLabel = if (file.dir) "打开文件夹" else "在主窗口定位",
                            onClick = {
                                if (file.dir) model.navigateOther(file.path)
                                else model.act(Action.Do(com.wangfind.android.model.Op.LOCATE, listOf(file)))
                            }
                        ).padding(horizontal = SpacingTokens.lg, vertical = SpacingTokens.xs)
                            .heightIn(min = SpacingTokens.touch), verticalAlignment = Alignment.CenterVertically) {
                            Icon(if (file.dir) Icons.Default.Folder else Icons.AutoMirrored.Filled.InsertDriveFile,
                                if (file.dir) "文件夹" else "文件", tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(SpacingTokens.md))
                            Text(displayText(file.name), maxLines = 2, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    if (pane.nextPage) item {
                        TextButton(onClick = { model.loadOther(true) }, enabled = !pane.loading) { Text("加载更多") }
                    }
                }
            }
            AlternatePasteControls(state, pane, model::proposeAlternatePaste, model::pasteToAlternate)
        }
    }
}
