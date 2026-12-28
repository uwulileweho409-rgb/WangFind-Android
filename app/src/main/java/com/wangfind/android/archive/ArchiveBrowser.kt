package com.wangfind.android.archive

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Sort
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wangfind.android.ui.ShapeTokens
import com.wangfind.android.ui.SpacingTokens
import com.wangfind.android.ui.bytes
import com.wangfind.android.ui.displayText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

@Stable
internal class ArchivePosition(initial: String) {
    var folder by mutableStateOf("")
    var query by mutableStateOf(initial.take(256))
    var number by mutableIntStateOf(0)
    var order by mutableStateOf(ArchiveOrder.NAME)
    var focus by mutableStateOf<String?>(null)

    fun navigate(path: String, selection: String? = null) {
        folder = path
        query = ""
        number = 0
        focus = selection
    }

    fun search(next: String) {
        if (next.length > 256) return
        query = next
        number = 0
        focus = null
    }

    companion object {
        val Saver = listSaver<ArchivePosition, Any>(
            save = { listOf(it.folder, it.query, it.number, it.order.name, it.focus.orEmpty()) },
            restore = { values ->
                ArchivePosition(values[1] as String).apply {
                    folder = values[0] as String
                    number = values[2] as Int
                    order = ArchiveOrder.valueOf(values[3] as String)
                    focus = (values[4] as String).ifEmpty { null }
                }
            }
        )
    }
}

@Composable
internal fun rememberArchivePosition(initial: String) =
    rememberSaveable(saver = ArchivePosition.Saver) { ArchivePosition(initial) }

@Composable
internal fun ArchiveBrowser(
    snapshot: ArchiveLoad.Ready, fileName: String, state: ArchivePosition, retry: () -> Unit, exit: () -> Unit
) {
    val catalog = snapshot.catalog
    val folder = state.folder.takeIf { catalog[it]?.directory == true }.orEmpty()
    val query = state.query
    val searching = query.isNotBlank()
    val focusManager = LocalFocusManager.current
    var info by rememberSaveable { mutableStateOf<String?>(null) }
    val order = state.order
    val requested = state.number
    val focus = state.focus
    val results = key(catalog, order) {
        val sorted by produceState<ArchiveResults?>(null) {
            value = withContext(Dispatchers.Default) {
                val job = currentCoroutineContext()
                catalog.sorted(order) { job.ensureActive() }
            }
        }
        sorted
    }
    val page = if (results == null) null else key(results, folder, query, requested, focus) {
        val current by produceState<ArchivePage?>(null) {
            value = withContext(Dispatchers.Default) {
                val job = currentCoroutineContext()
                results.page(folder, query, requested, focus) { job.ensureActive() }
            }
        }
        current
    }

    fun go(path: String, selection: String? = null) {
        focusManager.clearFocus()
        info = null
        state.navigate(path, selection)
    }
    fun back() {
        when {
            info != null -> info = null
            query.isNotEmpty() -> go(folder)
            folder.isNotEmpty() -> go(folder.substringBeforeLast('/', ""), folder)
            else -> exit()
        }
    }
    BackHandler { back() }
    BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
        // Leave room for results on a landscape phone with the keyboard open.
        val tight = maxHeight < 268.dp
        Column(Modifier.fillMaxSize()) {
            if (!tight) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = SpacingTokens.xs),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = ::back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回") }
                    Column(Modifier.weight(1f)) {
                        ArchiveName(fileName, "", MaterialTheme.typography.titleMedium)
                        Text(
                            "只读 · " + catalog.root.files + " 个文件 · " + bytes(snapshot.bytes),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1, overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(onClick = retry) { Icon(Icons.Default.Refresh, "重新读取压缩包") }
                    IconButton(onClick = { info = "" }) { Icon(Icons.Default.Info, "压缩包属性") }
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(start = if (tight) 0.dp else SpacingTokens.lg,
                    end = SpacingTokens.xs, top = SpacingTokens.xs),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (tight) IconButton(onClick = ::back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回") }
                TextField(
                    value = query, onValueChange = state::search, singleLine = true,
                    modifier = Modifier.weight(1f),
                    textStyle = MaterialTheme.typography.bodyLarge,
                    placeholder = { Text("搜索包内文件或 ext:pdf", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    leadingIcon = { Icon(Icons.Default.Search, null) },
                    trailingIcon = {
                        if (query.isNotEmpty()) IconButton(onClick = { state.search("") }) {
                            Icon(Icons.Default.Close, "清空搜索")
                        }
                    },
                    shape = ShapeTokens.surface,
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent
                    ),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() })
                )
                OrderMenu(order) {
                    state.order = it
                    state.number = 0
                    state.focus = null
                }
            }
            if (!tight) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = SpacingTokens.touch)
                        .padding(start = SpacingTokens.sm, end = SpacingTokens.lg),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (searching) {
                        Text("全部目录", Modifier.weight(1f).padding(start = SpacingTokens.sm),
                            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    } else {
                        Crumbs(folder, Modifier.weight(1f)) { go(it) }
                    }
                    if (page != null) {
                        Text(order.label + " · " + page.total + " 项", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            Box(Modifier.fillMaxWidth().weight(1f)) {
                when {
                    page == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    page.total == 0 -> Text(
                        if (searching) "包内没有匹配项" else "这个目录是空的",
                        Modifier.align(Alignment.Center), color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    else -> key(page) {
                        val scroll = rememberLazyListState(initialFirstVisibleItemIndex = maxOf(0, page.focusIndex))
                        LazyColumn(Modifier.fillMaxSize(), state = scroll) {
                            itemsIndexed(page.entries, key = { _, item -> item.path }) { i, item ->
                                ArchiveLine(item, query, highlighted = page.focusIndex == i,
                                    open = {
                                        if (item.directory) go(item.path)
                                        else {
                                            focusManager.clearFocus()
                                            info = item.path
                                        }
                                    },
                                    details = {
                                        focusManager.clearFocus()
                                        info = item.path
                                    }
                                )
                            }
                            if (tight && page.pages > 1) item {
                                Pagination(page) {
                                    state.focus = null
                                    state.number = it
                                }
                            }
                        }
                    }
                }
            }
            if (!tight && page != null && page.pages > 1) {
                Pagination(page) {
                    state.focus = null
                    state.number = it
                }
            }
        }
    }
    info?.let { catalog[it] }?.let { item ->
        ArchiveDetails(item, fileName, snapshot.bytes, showLocation = searching,
            dismiss = { info = null },
            navigate = { if (item.directory) go(item.path) else go(item.parent, item.path) }
        )
    }
}

@Composable
private fun Crumbs(folder: String, modifier: Modifier, open: (String) -> Unit) {
    val scroll = rememberScrollState()
    LaunchedEffect(folder, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
    Row(modifier.horizontalScroll(scroll), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { open("") }) { Text("根目录") }
        val parts = remember(folder) { folder.split('/').filter(String::isNotEmpty) }
        parts.forEachIndexed { i, name ->
            Text("›", color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onClick = { open(parts.take(i + 1).joinToString("/")) }) {
                Text(displayText(name), Modifier.widthIn(max = 180.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun OrderMenu(order: ArchiveOrder, choose: (ArchiveOrder) -> Unit) {
    var visible by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { visible = true }) {
            Icon(Icons.AutoMirrored.Filled.Sort, "排序方式，当前按" + order.label)
        }
        DropdownMenu(expanded = visible, onDismissRequest = { visible = false }) {
            ArchiveOrder.entries.forEach { choice ->
                DropdownMenuItem(text = {
                    Text(choice.label, color = if (choice == order) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurface)
                }, onClick = {
                    visible = false
                    choose(choice)
                })
            }
        }
    }
}

@Composable
private fun Pagination(page: ArchivePage, request: (Int) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = SpacingTokens.sm),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(enabled = page.number > 0, onClick = { request(page.number - 1) }) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, "上一页")
        }
        Text(
            (page.number + 1).toString() + " / " + page.pages,
            Modifier.padding(horizontal = SpacingTokens.lg),
            style = MaterialTheme.typography.labelLarge
        )
        IconButton(enabled = page.number + 1 < page.pages, onClick = { request(page.number + 1) }) {
            Icon(Icons.AutoMirrored.Filled.ArrowForward, "下一页")
        }
    }
}
