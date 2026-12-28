package com.wangfind.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangfind.android.model.Action
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Op
import com.wangfind.android.model.Page
import com.wangfind.android.model.UiState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** A and B are comparison layouts compiled only into androidTest. C uses the shipping page. */
@RunWith(AndroidJUnit4::class)
class ConceptScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun compareUsingTheSameItemsAndActions() {
        val save = captureOption("wfCapture") == "true"
        val examples = listOf(designData(Page.HOME), designData(Page.FILES))
        var target by mutableStateOf(examples.first())
        var variant by mutableStateOf("a")
        val received = mutableListOf<Action>()
        val dispatch: (Action) -> Unit = { received.add(it) }
        compose.setContent {
            RenderViewport(Viewport(393, 786)) {
                key(variant, target.page) {
                    if (variant == "c") {
                        WangFindApp(target, dispatch)
                    } else {
                        ComparisonLayout(target, dense = variant == "b", dispatch = dispatch)
                    }
                }
            }
        }
        for (state in examples) {
            val sample = state.items.first { !it.dir }
            for (code in listOf("a", "b", "c")) {
                compose.runOnIdle {
                    received.clear()
                    variant = code
                    target = state
                }
                val label = "concept-${state.page.name.lowercase()}-$code"
                compose.onNodeWithText(sample.name).assertIsDisplayed()
                if (save) compose.saveViewport(label)
                val search = if (code == "c" && state.page == Page.HOME) {
                    compose.onNodeWithText("搜索文件名、拼音或路径")
                } else compose.onNodeWithContentDescription("全局搜索")
                search.assertIsDisplayed().performClick()
                compose.onNodeWithText(sample.name).performClick()
                compose.runOnIdle {
                    assertEquals(
                        label,
                        listOf(Action.Go(Page.SEARCH), Action.Do(Op.OPEN, listOf(sample))),
                        received.toList(),
                    )
                }
            }
        }
    }
}

@Composable
private fun ComparisonLayout(state: UiState, dense: Boolean, dispatch: (Action) -> Unit) {
    val home = state.page == Page.HOME
    WangFindTheme(dark = false) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                if (dense) Workbar(state, dispatch) else MinimalBar(state, dispatch)
                LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                    items(state.items, key = { it.path }) { entry ->
                        val open: () -> Unit = {
                            if (entry.dir) dispatch(Action.Browse(entry.path))
                            else dispatch(Action.Do(Op.OPEN, listOf(entry)))
                        }
                        if (dense) DenseEntry(entry, home, open, dispatch)
                        else MinimalEntry(entry, home, open, dispatch)
                    }
                }
                Navigation(state.page, rail = false, send = dispatch)
            }
        }
    }
}

@Composable
private fun ComparisonAction(icon: ImageVector, label: String, click: () -> Unit) {
    IconButton(onClick = click) { Icon(icon, label) }
}

@Composable
private fun MinimalBar(state: UiState, dispatch: (Action) -> Unit) {
    val home = state.page == Page.HOME
    Row(
        Modifier.fillMaxWidth().heightIn(min = 72.dp).padding(start = 20.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            if (home) "望寻" else "Download", style = MaterialTheme.typography.headlineMedium,
            modifier = Modifier.weight(1f),
        )
        ComparisonAction(Icons.Default.Search, "全局搜索") { dispatch(Action.Go(Page.SEARCH)) }
        ComparisonAction(Icons.Default.Settings, "设置") { dispatch(Action.Go(Page.SETTINGS)) }
    }
    if (home) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
            TextButton(onClick = { dispatch(Action.Go(Page.FAVORITES)) }) { Text("收藏夹") }
            TextButton(onClick = { dispatch(Action.Go(Page.RECENT)) }) { Text("最近访问") }
            TextButton(onClick = { dispatch(Action.Go(Page.TRASH)) }) { Text("回收站") }
        }
        Section("最近新增")
    } else {
        TextButton(
            onClick = { dispatch(Action.Browse(state.roots.keys.first())) },
            modifier = Modifier.padding(start = 12.dp),
        ) { Text("内部存储  /  Download") }
    }
}

@Composable
private fun MinimalEntry(entry: Entry, home: Boolean, open: () -> Unit, dispatch: (Action) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = open)
            .heightIn(min = 76.dp).padding(start = 20.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            if (entry.dir) Icons.Outlined.Folder else Icons.Outlined.Description,
            null, Modifier.size(30.dp), tint = colors.primary,
        )
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(entry.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
            Spacer(Modifier.height(3.dp))
            val detail = listOfNotNull(
                if (home) entry.source else null, if (!entry.dir) bytes(entry.size) else null, dateText(entry.modified),
            ).joinToString(" · ")
            Text(detail, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        }
        if (home) {
            ComparisonAction(Icons.Default.FolderOpen, "定位 ${entry.name}") {
                dispatch(Action.Do(Op.LOCATE, listOf(entry)))
            }
        } else {
            ComparisonAction(Icons.Default.Info, "查看位置 ${entry.name}") {
                dispatch(Action.Do(Op.LOCATE, listOf(entry)))
            }
        }
    }
}

@Composable
private fun Workbar(state: UiState, dispatch: (Action) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val home = state.page == Page.HOME
    Row(
        Modifier.fillMaxWidth().background(colors.secondaryContainer).padding(start = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(if (home) "收件箱" else "文件", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
        ComparisonAction(Icons.Default.Search, "全局搜索") { dispatch(Action.Go(Page.SEARCH)) }
        ComparisonAction(Icons.Default.Refresh, "刷新") { dispatch(Action.Refresh) }
        ComparisonAction(Icons.Default.SelectAll, "全选") { dispatch(Action.Select(state.items.map { it.path }.toSet())) }
        ComparisonAction(Icons.Default.Settings, "设置") { dispatch(Action.Go(Page.SETTINGS)) }
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (home) {
            TextButton(onClick = { dispatch(Action.Go(Page.FAVORITES)) }) { Text("收藏夹") }
            TextButton(onClick = { dispatch(Action.Go(Page.RECENT)) }) { Text("最近访问") }
            TextButton(onClick = { dispatch(Action.Go(Page.TRASH)) }) { Text("回收站") }
        } else {
            state.tabs.forEachIndexed { i, path ->
                TextButton(onClick = { dispatch(Action.Tab(i)) }) {
                    Text(
                        path.substringAfterLast('/'),
                        fontWeight = if (state.tab == i) FontWeight.Bold else FontWeight.Normal,
                    )
                }
            }
            ComparisonAction(Icons.Default.Add, "添加标签页") { dispatch(Action.AddTab) }
        }
        Spacer(Modifier.weight(1f))
        Text("${state.items.size} 项", style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.width(8.dp))
    }
    if (!home) {
        Text(
            "内部存储  /  Download", Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelLarge,
        )
    }
    Row(
        Modifier.fillMaxWidth().background(colors.surfaceContainerLow).padding(start = 48.dp, end = 46.dp, top = 6.dp, bottom = 6.dp),
    ) {
        Text("名称", Modifier.weight(1f), style = MaterialTheme.typography.labelSmall)
        Text("大小", Modifier.width(66.dp), style = MaterialTheme.typography.labelSmall)
        Text("时间", Modifier.width(44.dp), style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun DenseEntry(entry: Entry, home: Boolean, open: () -> Unit, dispatch: (Action) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = open).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            Icon(kindIcon(entry.kind), null, Modifier.size(22.dp), tint = kindColor(entry.kind))
        }
        Column(Modifier.weight(1f).padding(end = 4.dp)) {
            Text(entry.name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 14.sp, lineHeight = 20.sp)
            if (home) Text(entry.source, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
        }
        Text(
            if (entry.dir) "文件夹" else bytes(entry.size),
            Modifier.width(66.dp), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
        )
        Text(dateText(entry.modified), Modifier.width(44.dp), style = MaterialTheme.typography.bodySmall)
        ComparisonAction(Icons.Default.FolderOpen, "定位 ${entry.name}") {
            dispatch(Action.Do(Op.LOCATE, listOf(entry)))
        }
    }
    HorizontalDivider(Modifier.padding(start = 48.dp), color = colors.outlineVariant)
}
