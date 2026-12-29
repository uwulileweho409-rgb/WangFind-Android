package com.wangfind.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.wangfind.android.model.Action
import com.wangfind.android.model.Entry
import com.wangfind.android.model.mayPurge
import com.wangfind.android.model.Op
import com.wangfind.android.model.Page
import com.wangfind.android.model.UiState
import com.wangfind.android.preview.Format
import com.wangfind.android.preview.formatFor
import com.wangfind.android.storage.FileFacts

internal fun Entry.canPreview(): Boolean {
    if (dir || pending || incompatible) return false
    if (ext.isNotEmpty() && !ext.removePrefix(".").equals(FileFacts.extension(name), ignoreCase = true)) return false
    // The local preview reader resolves the name again on open. Do not advertise a
    // different renderer solely because a stale MediaStore MIME hint was present.
    val resolved = if (path.startsWith("content://")) mime else FileFacts.mime(name)
    return formatFor(name, resolved) != Format.UNSUPPORTED
}

@Composable
internal fun ActionRow(
    entries: List<Entry>,
    trash: Boolean,
    menu: Boolean,
    send: (Action) -> Unit,
    show: (Panel) -> Unit,
) {
    if (!trash && entries.any { it.pending }) {
        Hint("部分文件的写入状态尚未确认。请取消选择后重新检查。")
        return
    }
    val colors = MaterialTheme.colorScheme
    fun perform(op: Op) = send(Action.Do(op, entries))
    Row(
        Modifier.fillMaxWidth().background(colors.surfaceContainerLow).padding(horizontal = 4.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val cell = Modifier.weight(1f)
        if (trash) {
            Command(Icons.Default.Restore, "还原", cell) { perform(Op.RESTORE) }
            if (entries.mayPurge()) {
                Command(Icons.Default.DeleteForever, "永久删除", cell, colors.error) {
                    show(Panel.Remove(entries, purge = true))
                }
            }
        } else {
            Command(Icons.Default.ContentCopy, "复制", cell) { perform(Op.COPY) }
            Command(Icons.Default.ContentCut, "剪切", cell) { perform(Op.CUT) }
            if (entries.none { it.dir || it.pending }) {
                Command(Icons.Default.Share, "分享", cell) { perform(Op.SHARE) }
            }
            Command(Icons.Default.DeleteOutline, "删除", cell, colors.error) {
                show(Panel.Remove(entries, purge = false))
            }
            if (!menu) {
                Command(Icons.Default.MoreHoriz, "更多", cell) { show(Panel.Menu(entries)) }
            }
        }
    }
}

@Composable
internal fun ItemMenu(
    entries: List<Entry>,
    state: UiState,
    send: (Action) -> Unit,
    show: (Panel) -> Unit,
) {
    val trash = state.page == Page.TRASH
    val item = entries.singleOrNull()
    fun perform(op: Op) = send(Action.Do(op, entries))
    if (item != null) {
        Section(displayText(item.name), displayText(if (trash) item.evidence else item.path))
    } else {
        Section("已选 ${entries.size} 项")
    }
    if (!trash && entries.any { it.pending }) {
        if (item != null && !state.picking && !item.incompatible) {
            Hint(PENDING_NOTICE)
            Option(Icons.Default.Info, "属性") { show(Panel.Details(item)) }
            Option(Icons.Default.FolderOpen, "打开所在文件夹") { perform(Op.LOCATE) }
        } else {
            Hint("文件状态已变化，请重新选择。")
        }
        return
    }
    if (trash && !entries.mayPurge()) {
        Hint("部分项目缺少可核验的回收记录。请先还原并核对文件。")
    }
    ActionRow(entries, trash, menu = true, send = send, show = show)
    if (item != null) {
        Option(Icons.Default.Info, "属性") { show(Panel.Details(item)) }
        if (state.selected.isEmpty() && !item.pending) {
            Option(Icons.Default.CheckCircleOutline, "多选") {
                send(Action.Select(setOf(item.path), item.takeIf { it.identity.isNotBlank() }))
            }
        }
    }
    if (trash || entries.any { it.pending }) return
    if (item != null) {
        if (!item.dir) {
            if (item.canPreview()) Option(Icons.Default.Visibility, "预览") { perform(Op.PREVIEW) }
            if (!item.pending) Option(Icons.AutoMirrored.Filled.OpenInNew, "使用其他应用打开") { perform(Op.OPEN_WITH) }
        }
        Option(Icons.Default.FolderOpen, "打开所在文件夹") { perform(Op.LOCATE) }
        Option(Icons.Default.AddBox, if (item.dir) "在新标签页打开" else "在新标签页打开所在文件夹") {
            perform(Op.NEW_TAB)
        }
        Option(Icons.Default.Link, "复制路径") { perform(Op.COPY_PATH) }
        val favorite = item.path in state.favorites
        Option(
            if (favorite) Icons.Default.Star else Icons.Default.StarBorder,
            if (favorite) "取消收藏" else "添加到收藏夹",
        ) { perform(Op.FAVORITE) }
        if (item.dir) Option(Icons.Default.DataUsage, "计算文件夹大小") { perform(Op.SIZE) }
        if (item.ext.removePrefix(".").equals("zip", true) && !item.dir && !item.pending) {
            Option(Icons.Default.FolderZip, "解压到新文件夹") { show(Panel.Name(Naming.UNZIP, entries)) }
        }
        Option(Icons.Default.Edit, "重命名") { show(Panel.Name(Naming.RENAME, entries)) }
    } else {
        Option(Icons.Default.Edit, "批量重命名") { show(Panel.Name(Naming.BATCH, entries)) }
    }
    if (entries.none { it.pending }) {
        Option(Icons.Default.Archive, "压缩为 ZIP") { show(Panel.Name(Naming.ZIP, entries)) }
    }
}

@Composable
private fun Property(file: Entry, key: String, value: String) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 7.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            key, Modifier.weight(.32f), color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
        if (file.pending || file.incompatible) {
            Text(displayText(value), Modifier.weight(.68f), style = MaterialTheme.typography.bodyMedium)
        } else {
            SelectionContainer(modifier = Modifier.weight(.68f)) {
                Text(displayText(value), style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
internal fun Properties(file: Entry, page: Page, perform: (Op) -> Unit) {
    val trash = page == Page.TRASH
    Section("属性")
    if (file.pending && !trash) {
        Hint(PENDING_NOTICE)
        Option(Icons.Default.FolderOpen, "打开所在文件夹") { perform(Op.LOCATE) }
    }
    Property(file, "名称", file.name)
    Property(file, if (trash) "原始路径" else "路径", if (trash) file.evidence else file.path)
    Property(file, "类型", if (file.dir) "文件夹" else file.mime.ifEmpty { file.kind })
    if (!file.dir) {
        Property(file, "大小", if (file.size < 0) "未知" else "${bytes(file.size)}（${file.size} 字节）")
    }
    if (trash) {
        Property(file, "移入时间", dateText(file.seen, detailed = true))
        return
    }
    Property(file, "修改时间", dateText(file.modified, detailed = true))
    if (file.added > 0) Property(file, "系统添加", dateText(file.added, detailed = true))
    if (file.seen > 0) Property(file, "首次发现", dateText(file.seen, detailed = true))
    if (file.confirmed > 0) Property(file, "最近确认", dateText(file.confirmed, detailed = true))
    if (file.baseline) Property(file, "索引记录", "首次扫描时已存在")
    if (file.pending) Property(file, "当前状态", "待确认")
    if (!file.dir) {
        Property(file, "推测来源", file.source.ifBlank { "未知" })
        if (file.evidence.isNotBlank()) {
            Property(file, if (page == Page.DUPLICATES) "重复分组" else "判断依据", file.evidence)
        }
        val certainty = when (file.confidence) {
            in 90..100 -> "较高"
            in 50..89 -> "一般"
            in 1..49 -> "较低"
            else -> null
        }
        if (certainty != null) Property(file, "来源可信度", certainty)
    }
    if (file.pending || file.incompatible) return
    HorizontalDivider(Modifier.padding(horizontal = 18.dp, vertical = 8.dp))
    Option(Icons.Default.Link, "复制路径") { perform(Op.COPY_PATH) }
    Option(Icons.Default.FolderOpen, "打开所在文件夹") { perform(Op.LOCATE) }
    if (file.dir) Option(Icons.Default.DataUsage, "计算文件夹大小") { perform(Op.SIZE) }
}
