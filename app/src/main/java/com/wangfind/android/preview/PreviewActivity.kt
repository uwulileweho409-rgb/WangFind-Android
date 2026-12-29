package com.wangfind.android.preview

import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wangfind.android.model.ThemeMode
import com.wangfind.android.storage.UserOptions
import com.wangfind.android.ui.WangFindTheme
import com.wangfind.android.ui.displayText
import java.io.File

/** Explicit internal activity. The file is checked again on every resume and PDF page change. */
class PreviewActivity : ComponentActivity() {
    private var generation by mutableIntStateOf(0)
    private var active by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val target = PreviewTarget.from(intent)
        val systemDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val mode = UserOptions(this).theme
        val dark = if (intent.hasExtra("dark")) intent.getBooleanExtra("dark", systemDark) else {
            when (mode) {
                ThemeMode.LIGHT -> false
                ThemeMode.SYSTEM -> systemDark
                else -> true
            }
        }
        val amoled = dark && mode.name == "AMOLED"
        val bars = if (dark) SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
            else SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.BLACK)
        enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
        setContent {
            WangFindTheme(dark) {
                val palette = MaterialTheme.colorScheme
                val black = androidx.compose.ui.graphics.Color.Black
                val colors = if (amoled) palette.copy(
                    surface = black, background = black,
                    surfaceContainerLowest = black, surfaceContainer = black
                ) else palette
                MaterialTheme(colorScheme = colors) {
                    Surface(Modifier.fillMaxSize()) {
                        PreviewScreen(target, generation, active) { onBackPressedDispatcher.onBackPressed() }
                    }
                }
            }
        }
        watchPreviewAccess(target) { allowed ->
            if (allowed) generation++
            active = allowed
        }
    }
}

@Composable
private fun PreviewScreen(target: PreviewTarget?, generation: Int, active: Boolean, back: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val path = target?.path.orEmpty()
    val title = if (active) remember(path) {
        displayText(File(path).name).ifBlank { "文件预览" }
    } else "文件预览"
    var page by rememberSaveable { mutableIntStateOf(0) }
    var attempt by remember { mutableIntStateOf(0) }
    val result: Preview = if (active) {
        key(generation, page, attempt) {
            val content by produceState<Preview>(Preview.Loading) {
                value = PreviewReader.read(context, path, page, target)
            }
            content
        }
    } else Preview.Loading
    val subtitle = when (result) {
        is Preview.Picture -> result.label
        is Preview.TextFile -> result.data.charset + if (result.data.truncated) " · 仅显示前 256 KB" else " · 文本"
        is Preview.Archive -> if (result.truncated) "仅显示前 20,000 项" else "共 " + result.items.size + " 项"
        else -> "文件预览"
    }
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = 4.dp, end = 16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回") }
            Column(Modifier.weight(1f).padding(horizontal = 6.dp, vertical = 6.dp)) {
                val dot = title.lastIndexOf('.')
                val suffix = if (dot > 0 && title.length - dot in 2..14) title.substring(dot) else ""
                Row(Modifier.fillMaxWidth()) {
                    Text(
                        title.removeSuffix(suffix), Modifier.weight(1f, fill = false).alignByBaseline(),
                        style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                    if (suffix.isNotEmpty()) Text(
                        suffix, Modifier.alignByBaseline(), style = MaterialTheme.typography.titleMedium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                }
                Text(subtitle, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Text("只读", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
            when (result) {
                Preview.Loading -> CircularProgressIndicator(Modifier.size(32.dp), strokeWidth = 3.dp)
                is Preview.Picture -> PicturePane(result, title) { page = it }
                is Preview.TextFile -> TextPane(result.data)
                is Preview.Archive -> ArchivePane(result)
                is Preview.Problem -> LazyColumn(
                    Modifier.fillMaxWidth(), contentPadding = PaddingValues(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    item {
                        Icon(Icons.Default.Info, null, Modifier.size(36.dp), tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.height(16.dp))
                        Text(result.message, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
                        Spacer(Modifier.height(12.dp))
                        if (result.retry) FilledTonalButton(onClick = { attempt++ }) { Text("重新读取") }
                        TextButton(onClick = back) { Text("返回文件") }
                    }
                }
            }
        }
    }
}

@Composable
private fun TextPane(document: TextPreview) {
    var size by rememberSaveable { mutableIntStateOf(16) }
    var mono by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        if (document.blocks.isEmpty()) {
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { Text("这是一个空文件") }
        } else {
            LazyColumn(
                Modifier.fillMaxWidth().weight(1f),
                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 16.dp)
            ) {
                items(document.blocks) { block ->
                    SelectionContainer {
                        Text(
                            block.removeSuffix("\n"), modifier = Modifier.fillMaxWidth(),
                            fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default,
                            fontSize = size.sp, lineHeight = (size * 1.65f).sp
                        )
                    }
                }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Row(
            Modifier.horizontalScroll(rememberScrollState()).heightIn(min = 56.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = { size -= 2 }, enabled = size > 12) { Icon(Icons.Default.TextDecrease, "减小字号") }
            TextButton(onClick = { size = 16 }) { Text("字号 " + size) }
            IconButton(onClick = { size += 2 }, enabled = size < 30) { Icon(Icons.Default.TextIncrease, "增大字号") }
            Spacer(Modifier.width(16.dp))
            FilterChip(
                selected = mono, onClick = { mono = !mono }, label = { Text("等宽字体") },
                leadingIcon = { Icon(Icons.Default.Code, null, Modifier.size(18.dp)) }
            )
        }
    }
}
