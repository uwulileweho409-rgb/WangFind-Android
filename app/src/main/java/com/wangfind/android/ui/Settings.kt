package com.wangfind.android.ui

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ManageSearch
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.wangfind.android.model.Action
import com.wangfind.android.model.ListDensity
import com.wangfind.android.model.ThemeMode
import com.wangfind.android.model.UiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun PermissionPage(state: UiState, send: (Action) -> Unit) {
    BoxWithConstraints(
        Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        val scale = LocalDensity.current.fontScale
        val compact = maxHeight < 520.dp * scale || maxWidth < 420.dp && scale >= 1.3f
        val gutter = if (compact) SpacingTokens.lg else SpacingTokens.xl
        // A short landscape window can keep both actions in one row. A narrow
        // split window needs the full width for each action, even when short.
        val inline = maxHeight < 460.dp && maxWidth >= 500.dp && scale <= 2f
        val tight = inline && maxHeight <= 360.dp
        val gap = when {
            tight -> SpacingTokens.xs
            compact -> SpacingTokens.sm
            else -> SpacingTokens.lg
        }
        Column(
            Modifier.widthIn(max = 508.dp).verticalScroll(rememberScrollState())
                .padding(horizontal = gutter, vertical = if (tight) SpacingTokens.xs else gutter),
            verticalArrangement = Arrangement.spacedBy(gap),
        ) {
            if (compact) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(SpacingTokens.md),
                ) {
                    WangFindMark()
                    Text("望寻", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                }
            } else {
                WangFindMark(Modifier.size(IconTokens.tile).align(Alignment.CenterHorizontally))
                Text(
                    "望寻", modifier = Modifier.fillMaxWidth().semantics { heading() },
                    style = MaterialTheme.typography.headlineLarge, textAlign = TextAlign.Center,
                )
                Text(
                    if (state.picking) "为其他应用选择文件" else "按名称、拼音、时间或来源找文件",
                    modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.titleMedium.copy(lineBreak = LineBreak.Heading),
                )
            }
            val request = when {
                Build.VERSION.SDK_INT < 30 -> "请允许望寻访问共享存储"
                compact -> "请允许望寻管理所有文件"
                else -> "请在系统设置中允许望寻管理所有文件"
            }
            val purpose = when {
                state.picking && compact -> "选择你要发送的文件"
                state.picking -> "浏览并选择要发送的本地文件"
                compact -> "搜索和整理下载内容"
                else -> "建立本地索引、浏览和整理文件"
            }
            Text(
                "$request，以便$purpose。",
                style = MaterialTheme.typography.bodyLarge.copy(lineBreak = LineBreak.Heading),
            )
            Text(
                if (compact) "文件索引和搜索记录仅存本机。其他应用的私有目录仍受保护。"
                else "文件名、路径和搜索记录仅存本机，不会上传。应用私有目录受保护，可在原应用中另存附件。",
                style = MaterialTheme.typography.bodyMedium.copy(lineBreak = LineBreak.Heading),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            state.error?.let { Text(displayText(it), color = MaterialTheme.colorScheme.error) }
            PermissionActions(inline, send)
        }
    }
}

@Composable
private fun PermissionActions(inline: Boolean, send: (Action) -> Unit) {
    @Composable fun Grant(modifier: Modifier) {
        Button(modifier = modifier.heightIn(min = 52.dp), onClick = { send(Action.Grant) }) {
            Text("授权访问文件")
        }
    }
    @Composable fun Decline(modifier: Modifier) {
        TextButton(modifier = modifier.heightIn(min = SpacingTokens.touch), onClick = { send(Action.Back) }) {
            Text("暂不授权")
        }
    }
    if (inline) {
        Row(
            Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SpacingTokens.md),
        ) {
            Decline(Modifier.weight(1f))
            Grant(Modifier.weight(1f))
        }
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(SpacingTokens.xs)) {
            Grant(Modifier.fillMaxWidth())
            Decline(Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun RowScope.AppearanceChoice(icon: ImageVector, label: String, active: Boolean, set: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val ink = if (active) colors.onSecondaryContainer else colors.onSurfaceVariant
    Column(
        Modifier.weight(1f).clip(ShapeTokens.control)
            .background(if (active) colors.secondaryContainer else Color.Transparent)
            .selectable(selected = active, role = Role.RadioButton, onClick = set)
            .heightIn(min = 64.dp).padding(horizontal = SpacingTokens.xs, vertical = SpacingTokens.sm),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(SpacingTokens.xs, Alignment.CenterVertically),
    ) {
        Icon(if (active) Icons.Default.Check else icon, null, tint = ink)
        Text(label, style = MaterialTheme.typography.labelMedium, color = ink, textAlign = TextAlign.Center)
    }
}

@Composable
private fun Appearance(state: UiState, send: (Action) -> Unit) {
    Section("外观")
    Row(
        Modifier.fillMaxWidth().selectableGroup().padding(horizontal = SpacingTokens.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ThemeMode.entries.forEach { theme ->
            val (icon, label) = when (theme) {
                ThemeMode.SYSTEM -> Icons.Default.BrightnessAuto to "跟随系统"
                ThemeMode.LIGHT -> Icons.Default.LightMode to "浅色"
                ThemeMode.DARK -> Icons.Default.DarkMode to "深色"
                ThemeMode.AMOLED -> Icons.Default.Brightness2 to "纯黑"
            }
            AppearanceChoice(icon, label, theme == state.theme) { send(Action.Theme(theme)) }
        }
    }
    Section("列表密度")
    Row(
        Modifier.fillMaxWidth().selectableGroup().padding(horizontal = SpacingTokens.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ListDensity.entries.forEach { mode ->
            val (icon, label) = when (mode) {
                ListDensity.COMPACT -> Icons.Default.DensitySmall to "紧凑"
                ListDensity.STANDARD -> Icons.Default.DensityMedium to "标准"
                ListDensity.RELAXED -> Icons.Default.DensityLarge to "宽松"
            }
            AppearanceChoice(icon, label, mode == state.density) { send(Action.Density(mode)) }
        }
    }
    ToggleOption(Icons.Default.Visibility, "显示隐藏文件", state.showHidden) { send(Action.ToggleHidden) }
}

@Composable
private fun About() {
    val app = LocalContext.current.applicationContext
    var version by remember(app) { mutableStateOf<String?>(null) }
    LaunchedEffect(app) {
        version = withContext(Dispatchers.IO) {
            try {
                @Suppress("DEPRECATION")
                app.packageManager.getPackageInfo(app.packageName, 0).versionName
            } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
                null
            }
        }
    }
    Section("关于望寻", version?.let { "WangFind  $it" } ?: "WangFind")
    Hint("文件索引和搜索历史保存在本机。望寻不会上传你的文件、路径和搜索记录。")
    Section("收件箱如何判断新增文件")
    Hint("首页默认先显示新增文件，再显示首次扫描时已有的历史文件。时间优先采用系统添加时间，缺失时新文件显示发现时间，历史文件采用原修改时间。发现时间可能晚于实际下载时间。")
    Hint("来源优先参考媒体库登记的写入应用，再按目录推测。通用下载目录通常无法区分具体应用。可在文件属性中查看判断依据。")
    Hint("系统可能限制后台运行。若文件迟迟未显示，请回到前台刷新。私有附件可从原应用另存到下载目录。")
    Spacer(Modifier.height(SpacingTokens.lg))
}

internal fun LazyGridScope.settings(state: UiState, send: (Action) -> Unit, show: (Panel) -> Unit) {
    wide { Appearance(state, send) }
    wide {
        HorizontalDivider(Modifier.padding(horizontal = SpacingTokens.lg))
        Section("索引管理")
        Option(
            Icons.Default.FilterAlt, "忽略规则", "已设置 ${state.ignored.size} 条自定义规则",
        ) { show(Panel.Rules) }
        if (!state.picking) Option(
            Icons.Default.Apps, "应用来源管理", "自定义名称、包名、目录和图标，重新归类文件",
        ) { show(Panel.Sources) }
        val scan = state.scan
        if (scan != null) {
            Option(Icons.Default.StopCircle, "取消扫描", displayText(scan.title)) { send(Action.CancelScan) }
        } else {
            Option(Icons.Default.Refresh, "检查文件变化") { send(Action.Refresh) }
            Option(Icons.AutoMirrored.Filled.ManageSearch, "重建索引", "重新扫描有权限访问的目录") { show(Panel.Rebuild) }
        }
    }
    wide {
        HorizontalDivider(Modifier.padding(horizontal = SpacingTokens.lg))
        Section("搜索设置")
        ToggleOption(
            Icons.Default.History, "记录搜索历史", state.recordSearch,
            if (state.recordSearch) "仅在本机保存搜索词" else "已暂停记录和历史建议。已有记录仍保存在本机。",
        ) { send(Action.RecordSearch(it)) }
        Option(Icons.Default.HistoryToggleOff, "清空搜索历史") { show(Panel.ClearHistory) }
    }
    wide {
        HorizontalDivider(Modifier.padding(horizontal = SpacingTokens.lg))
        Section("权限与任务")
        Option(Icons.Default.Security, "存储访问权限", "在系统设置中管理望寻的文件访问授权") { send(Action.Grant) }
        if (!state.picking) Option(Icons.Default.PendingActions, "任务管理") { send(Action.Tasks) }
    }
    wide {
        HorizontalDivider(Modifier.padding(horizontal = SpacingTokens.lg))
        About()
    }
}
