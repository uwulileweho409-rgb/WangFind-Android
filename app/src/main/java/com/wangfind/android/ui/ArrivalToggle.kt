package com.wangfind.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow

@Composable
internal inline fun ArrivalRow(
    group: ArrivalGroup?,
    crossinline toggle: (ArrivalKey) -> Unit,
    content: @Composable () -> Unit,
) {
    if (group == null) content()
    else Column(Modifier.fillMaxWidth()) {
        content()
        ArrivalToggle(group) { toggle(group.key) }
    }
}

@Composable
internal fun ArrivalToggle(group: ArrivalGroup, toggle: () -> Unit) {
    val label = if (group.expanded) "收起同期文件" else "展开同期文件"
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = label, onClick = toggle)
            .semantics { stateDescription = if (group.expanded) "已展开" else "已收起" }
            .heightIn(min = SpacingTokens.touch)
            .padding(horizontal = SpacingTokens.lg, vertical = SpacingTokens.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(SpacingTokens.sm),
    ) {
        Icon(
            if (group.expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
            label, Modifier.size(IconTokens.action), tint = MaterialTheme.colorScheme.primary,
        )
        Text(
            "同期发现 ${group.count} 项",
            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
        )
        Text(
            group.folder, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
