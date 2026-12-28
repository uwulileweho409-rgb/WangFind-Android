package com.wangfind.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wangfind.android.model.Progress

@Composable
internal fun Tool(icon: ImageVector, label: String, click: () -> Unit) {
    IconButton(onClick = click) { Icon(icon, label) }
}

@Composable
internal fun Command(
    icon: ImageVector,
    label: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurface,
    action: () -> Unit,
) {
    Column(
        modifier.clip(ShapeTokens.control).clickable(role = Role.Button, onClick = action)
            .heightIn(min = 56.dp).padding(horizontal = 3.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(icon, null, tint = color)
        Spacer(Modifier.height(4.dp))
        Text(
            label, color = color, style = MaterialTheme.typography.labelMedium,
            maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
        )
    }
}

@Composable
internal fun Section(
    title: String,
    subtitle: String? = null,
    reserveSubtitle: Boolean = false,
    actions: @Composable RowScope.() -> Unit = {},
) {
    Row(
        Modifier.fillMaxWidth().padding(start = SpacingTokens.lg, end = SpacingTokens.sm)
            .heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
            // Keep the rendered paragraph and its accessibility layout identical. In Compose
            // 1.7 the plain String fast path rebuilds a separate, parent-width paragraph for
            // GetTextLayoutResult even when the visible text took only its intrinsic width.
            Text(
                AnnotatedString(title), style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.fillMaxWidth().semantics { heading() },
            )
            if (!subtitle.isNullOrBlank() || reserveSubtitle) {
                // Vendor CJK glyphs can exceed the nominal line height. Use the count's
                // actual fallback fonts for the empty line as well, without announcing a
                // placeholder or a fictitious result to accessibility services.
                val waiting = subtitle.isNullOrBlank()
                Text(
                    if (waiting) "项 0" else subtitle.orEmpty(),
                    modifier = if (waiting) Modifier.clearAndSetSemantics {} else Modifier,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (waiting) Color.Transparent else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = if (reserveSubtitle) 1 else Int.MAX_VALUE, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        actions()
    }
}

@Composable
internal fun Option(
    icon: ImageVector,
    label: String,
    description: String? = null,
    color: Color = MaterialTheme.colorScheme.onSurface,
    trailing: @Composable RowScope.() -> Unit = {},
    action: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = action)
            .heightIn(min = 56.dp).padding(horizontal = SpacingTokens.lg, vertical = SpacingTokens.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = color)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(label, color = color, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (!description.isNullOrEmpty()) {
                Text(
                    description, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        trailing()
    }
}

@Composable
internal fun ToggleOption(
    icon: ImageVector,
    label: String,
    checked: Boolean,
    description: String? = null,
    set: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().toggleable(checked, role = Role.Switch, onValueChange = set)
            .heightIn(min = 56.dp).padding(horizontal = SpacingTokens.lg, vertical = SpacingTokens.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null)
        Spacer(Modifier.width(SpacingTokens.lg))
        Column(Modifier.weight(1f).padding(end = SpacingTokens.sm)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            if (!description.isNullOrBlank()) {
                Text(description, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
internal fun Hint(
    message: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    Text(
        message, modifier.padding(horizontal = SpacingTokens.lg, vertical = SpacingTokens.sm),
        style = MaterialTheme.typography.bodyMedium, color = color,
    )
}

@Composable
internal fun Empty(
    title: String,
    body: String,
    icon: ImageVector = Icons.Default.FolderOpen,
    action: @Composable () -> Unit = {},
) {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 26.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            Modifier.size(60.dp).background(MaterialTheme.colorScheme.surfaceContainer, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, Modifier.size(30.dp), tint = MaterialTheme.colorScheme.primary)
        }
        Text(title, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        Text(
            body, style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
        )
        action()
    }
}

@Composable
internal fun Busy(label: String) {
    Row(
        Modifier.fillMaxWidth().padding(22.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center,
    ) {
        CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
        Spacer(Modifier.width(12.dp))
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun ProgressLine(progress: Progress, cancel: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().enterMotion(Unit, initial = true, duration = MotionTokens.quick)
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .padding(start = 18.dp, end = 8.dp, bottom = 8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
                Text(progress.title, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (progress.detail.isNotBlank()) {
                    Text(
                        displayText(progress.detail), style = MaterialTheme.typography.bodySmall,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            TextButton(onClick = cancel) { Text("取消") }
        }
        val fraction = progress.fraction
        val track = Modifier.fillMaxWidth().padding(end = 10.dp)
        if (fraction == null || !fraction.isFinite()) {
            LinearProgressIndicator(modifier = track)
        } else {
            LinearProgressIndicator(progress = { fraction.coerceIn(0f, 1f) }, modifier = track)
        }
    }
}

@Composable
internal fun Failure(message: String, retry: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(
        Modifier.fillMaxWidth().padding(horizontal = SpacingTokens.md, vertical = 6.dp)
            .background(colors.errorContainer, ShapeTokens.surface)
            .padding(horizontal = SpacingTokens.md, vertical = SpacingTokens.xs),
    ) {
        val stacked = maxWidth < 312.dp || LocalDensity.current.fontScale >= 1.3f
        val action: @Composable () -> Unit = {
            OutlinedButton(
                onClick = retry, contentPadding = PaddingValues(SpacingTokens.sm),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.onErrorContainer),
            ) {
                Icon(Icons.Default.Refresh, null, Modifier.size(IconTokens.inline))
                Spacer(Modifier.width(SpacingTokens.xs))
                Text("重试")
            }
        }
        Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Info, null, tint = colors.onErrorContainer)
                Text(
                    displayText(message), Modifier.weight(1f).padding(SpacingTokens.sm),
                    style = MaterialTheme.typography.bodyMedium, color = colors.onErrorContainer,
                )
                if (!stacked) action()
            }
            if (stacked) Box(Modifier.align(Alignment.End)) { action() }
        }
    }
}
