package com.wangfind.android.ui

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.CheckCircleOutline
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.ParagraphStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import com.wangfind.android.model.Entry
import com.wangfind.android.model.MatchHints
import com.wangfind.android.model.Page
import com.wangfind.android.model.Sort

internal fun kindIcon(kind: String): ImageVector = when (kind) {
    "文件夹" -> Icons.Default.Folder
    "文档" -> Icons.Default.Description
    "图片" -> Icons.Default.Image
    "视频" -> Icons.Default.PlayCircle
    "音频" -> Icons.Default.MusicNote
    "压缩包" -> Icons.Default.Archive
    "应用" -> Icons.Default.Android
    else -> Icons.AutoMirrored.Filled.InsertDriveFile
}

@Composable
internal fun kindColor(kind: String): Color {
    val dark = MaterialTheme.colorScheme.surface.luminance() < .45f
    return when (kind) {
        "文件夹", "压缩包" -> if (dark) Color(0xFFFFC573) else Color(0xFF995704)
        "文档" -> if (dark) Color(0xFFA9C9FF) else Color(0xFF315BA3)
        "图片", "应用" -> MaterialTheme.colorScheme.primary
        "视频" -> if (dark) Color(0xFFFFADAD) else Color(0xFFA63443)
        "音频" -> if (dark) Color(0xFFDAB5FF) else Color(0xFF7746AC)
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
}

/** A format mark lives inside the document icon. The full, scalable name and extension
 * stay in the adjacent text and accessibility node. Never truncate an icon to "PD".
 */
internal fun sizeFormatMark(paint: Paint, symbol: String, side: Float) {
    paint.textSize = side * if (symbol.length == 1) .45f else .32f
    val width = paint.measureText(symbol)
    val available = .68f * side
    if (width > available) paint.textSize *= available / width
}

@Composable
internal fun FileBadge(entry: Entry, large: Boolean = false) {
    val suffix = entry.ext.lowercase().removePrefix(".")
    val symbol = when (suffix) {
        "pdf" -> "PDF"
        "doc", "docm", "docx" -> "W"
        "xls", "xlsm", "xlsx", "csv" -> "X"
        "ppt", "pptx" -> "P"
        "zip", "7z", "rar", "tar" -> suffix.uppercase()
        "apk" -> "APK"
        else -> ""
    }
    val kind = if (entry.dir) "文件夹" else entry.kind
    val tone = kindColor(
        when (symbol) {
            "P", "PDF" -> "视频"
            "X" -> "图片"
            else -> kind
        }
    )
    val side = if (large) IconTokens.tile else DensityTokens.current.thumbnail
    Box(Modifier.size(side), contentAlignment = Alignment.Center) {
        when {
            entry.dir -> Icon(
                Icons.Default.Folder, null, tint = Color(0xFFE0A338),
                modifier = Modifier.fillMaxSize(),
            )
            symbol.isEmpty() -> Box(
                Modifier.fillMaxSize().background(tone.copy(alpha = .12f), RoundedCornerShape(12.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(kindIcon(kind), null, tint = tone, modifier = Modifier.fillMaxSize(.60f))
            }
            else -> Spacer(
                Modifier.fillMaxSize().drawWithCache {
                    val lettering = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                        color = tone.toArgb()
                        typeface = Typeface.DEFAULT_BOLD
                        textAlign = Paint.Align.CENTER
                    }
                    val w = size.width
                    val h = size.height
                    val outline = Path().apply {
                        moveTo(.10f * w, .03f * h)
                        lineTo(.64f * w, .03f * h)
                        lineTo(.90f * w, .29f * h)
                        lineTo(.90f * w, .97f * h)
                        lineTo(.10f * w, .97f * h)
                        close()
                    }
                    val fold = Path().apply {
                        moveTo(.64f * w, .03f * h)
                        lineTo(.64f * w, .29f * h)
                        lineTo(.90f * w, .29f * h)
                        close()
                    }
                    sizeFormatMark(lettering, symbol, size.minDimension)
                    val baseline = .55f * h - (lettering.ascent() + lettering.descent()) / 2f
                    onDrawBehind {
                        drawPath(outline, tone.copy(alpha = .14f))
                        drawPath(fold, tone.copy(alpha = .48f))
                        drawContext.canvas.nativeCanvas.drawText(symbol, .5f * w, baseline, lettering)
                    }
                },
            )
        }
        if (kind == "图片") ImageThumbnail(entry)
    }
}

@Composable
private fun MarkedText(
    label: String,
    terms: List<String>,
    primary: Boolean,
    centered: Boolean = false,
    lines: Int = 1,
    ranges: List<IntRange> = emptyList(),
    keepSuffix: Boolean = false,
    parentPrefix: Int? = null,
    sizeRange: IntRange? = null,
) {
    val colors = MaterialTheme.colorScheme
    val marked = remember(label, terms, ranges, colors) {
        if (ranges.isEmpty() && terms.none { it.isNotEmpty() && label.contains(it, ignoreCase = true) }) {
            return@remember AnnotatedString(label)
        }
        buildAnnotatedString {
            append(label)
            val highlight = SpanStyle(
                color = colors.onPrimaryContainer, background = colors.primaryContainer,
                fontWeight = FontWeight.Bold,
            )
            ranges.forEach { addStyle(highlight, it.first, it.last + 1) }
            for (term in terms) {
                if (term.isEmpty()) continue
                var cursor = label.indexOf(term, ignoreCase = true)
                var marks = 0
                while (cursor >= 0 && marks++ < 32) {
                    addStyle(highlight, cursor, cursor + term.length)
                    cursor = label.indexOf(term, cursor + term.length, ignoreCase = true)
                }
            }
        }
    }
    val split = if (keepSuffix) extensionOffset(label) else -1
    val color = if (primary) colors.onSurface else colors.onSurfaceVariant
    val style = if (primary) DensityTokens.current.title else MaterialTheme.typography.bodySmall
    if (sizeRange != null) {
        // Android can split "602 B" after a long writer name. Only when
        // this happens, break before the size without changing the text or
        // highlight offsets. Re-evaluate the natural lines after a resize.
        var splitWidth by remember(marked, sizeRange, LocalDensity.current) { mutableIntStateOf(-1) }
        val detail = remember(marked, sizeRange, splitWidth) {
            if (splitWidth < 0) marked else buildAnnotatedString {
                append(marked)
                addStyle(ParagraphStyle(), sizeRange.first, marked.length)
            }
        }
        Text(
            detail, color = color, style = style, maxLines = lines, overflow = TextOverflow.Ellipsis,
            onTextLayout = { layout ->
                val width = layout.layoutInput.constraints.maxWidth
                if (splitWidth >= 0) {
                    if (splitWidth != width) splitWidth = -1
                } else if (layout.lineCount < lines &&
                    layout.getLineForOffset(sizeRange.first) != layout.getLineForOffset(sizeRange.last)
                ) splitWidth = width
            },
        )
    } else if (split < 0 && parentPrefix == null) {
        Text(
            marked, textAlign = if (centered) TextAlign.Center else TextAlign.Start,
            color = color, style = style, maxLines = lines, overflow = TextOverflow.Ellipsis,
        )
    } else {
        FileNameText(marked, split, style, color, lines, centered, parentPrefix)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun FileTile(
    entry: Entry,
    page: Page,
    grid: Boolean,
    selection: Boolean,
    checked: Boolean,
    starred: Boolean,
    picking: Boolean,
    terms: List<String>,
    hints: MatchHints?,
    focused: Boolean,
    location: LocationLabel?,
    shortLandscape: Boolean,
    compactIme: Boolean = false,
    sort: Sort = Sort.NEWEST,
    onTap: () -> Unit,
    onSelect: () -> Unit,
    onMenu: () -> Unit,
    onLocate: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val style = DensityTokens.current
    val name = remember(entry.name, entry.path, hints) { entry.nameLabel(hints) }
    val title = name.value
    val path = remember(entry.path, entry.root, entry.evidence, page, hints, location) {
        when (page) {
            Page.FILES -> HighlightLabel("")
            Page.HOME -> if (location != null) entry.parentLabel(null, location) else entry.parentLabel(null).let { parent ->
                if (parent.value.equals("Download", true) || parent.value.equals("Downloads", true)) {
                    HighlightLabel("")
                } else parent
            }
            Page.TRASH -> HighlightLabel(displayText(entry.evidence.substringBeforeLast('/')))
            else -> entry.parentLabel(hints, location)
        }
    }
    val subject = if (location == null || path.value.isEmpty()) title else "$title，${path.value}"
    val fallback = if (hints == null) terms else emptyList()
    val showCheck = if (picking) entry.canAttach() else selection && !entry.pending
    val locating = page == Page.HOME || page == Page.SEARCH
    val enlarged = !grid && locating && LocalDensity.current.fontScale >= 1.3f &&
        !(shortLandscape && page == Page.HOME)
    val unselectable = if (picking) !entry.dir && !entry.canAttach() else selection && entry.pending
    // Directory rows retain the locate transition. Idle search rows have no transparent
    // paint pass or per-row animation coroutine. In selection mode draw without recomposing.
    val tint = if (page == Page.FILES || selection || checked || focused) {
        val rowTint = animateColorAsState(
            targetValue = when {
                checked -> colors.secondaryContainer
                focused -> colors.primaryContainer
                else -> Color.Transparent
            },
            animationSpec = tween(MotionTokens.quick), label = "file-row-state",
        )
        Modifier.drawBehind {
            val value = rowTint.value
            if (value.alpha > 0f) drawRect(value)
        }
    } else Modifier
    val modifier = Modifier
        .fillMaxWidth()
        .then(if (grid) Modifier.padding(SpacingTokens.xs).clip(ShapeTokens.surface) else Modifier)
        .then(tint)
        .then(if (showCheck) Modifier.semantics { selected = checked } else Modifier)
        .combinedClickable(
            enabled = !unselectable, role = Role.Button, onClick = onTap,
            onClickLabel = when {
                showCheck -> if (checked) "取消选择" else "选择"
                unselectable && entry.incompatible -> "接收应用不支持此类型"
                unselectable -> "写入状态待确认，无法选择"
                entry.pending -> "查看待确认文件属性"
                entry.dir -> "打开文件夹"
                page == Page.TRASH -> "查看回收选项"
                else -> "打开文件"
            },
            onLongClickLabel = "选择项目",
            onLongClick = if (entry.pending || picking && !showCheck) null else onSelect,
        )
    val match = hints?.reason.orEmpty().takeIf { page == Page.SEARCH }.orEmpty()
    // A landscape IME may leave less than one four-line row. Keep the
    // match reason and source together without shrinking the touch targets.
    val shortKeyboard = page == Page.SEARCH && shortLandscape && compactIme
    val separateMatch = enlarged && !shortKeyboard
    val detail = entry.listMetadata(page, sort, hints, separateMatch)
    if (grid) {
        Column(
            modifier.padding(horizontal = 4.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(Modifier.fillMaxWidth().heightIn(min = IconTokens.tile + SpacingTokens.md), contentAlignment = Alignment.Center) {
                // Keep the two actions outside the thumbnail, including on a narrow two-column grid.
                val canLocate = locating && !picking && !selection
                val badge = if (canLocate) Modifier.padding(horizontal = SpacingTokens.touch)
                    .widthIn(max = IconTokens.tile).aspectRatio(1f) else Modifier
                Box(badge) {
                    FileBadge(entry, true)
                    if (starred) Star(Modifier.align(Alignment.BottomStart).offset(-SpacingTokens.xs, SpacingTokens.xs))
                }
                if (canLocate) {
                    Box(Modifier.align(Alignment.TopStart)) {
                        Tool(Icons.Default.FolderOpen, "定位 $subject", onLocate)
                    }
                }
                if (showCheck) {
                    SelectionMark(checked, Modifier.align(Alignment.TopEnd))
                } else if (!picking && !unselectable) {
                    MenuButton(subject, onMenu, Modifier.align(Alignment.TopEnd))
                }
            }
            MarkedText(
                title, fallback, primary = true, centered = true, lines = 2,
                ranges = name.ranges, keepSuffix = !entry.dir,
            )
            if (detail.value.isNotEmpty()) MarkedText(
                detail.value, emptyList(), primary = false, centered = true,
                lines = if (page == Page.FILES) 3 else 2, ranges = detail.ranges,
            )
            if ((locating || location != null) && path.value.isNotEmpty()) {
                MarkedText(
                    path.value, fallback, primary = false, centered = true, lines = 2, ranges = path.ranges,
                    parentPrefix = if (locating) parentPrefixToKeep(path.value, entry.root, location) else null,
                )
            }
        }
    } else {
        Row(
            modifier.padding(start = SpacingTokens.lg, end = SpacingTokens.xs).heightIn(min = style.minimum),
            // A multiline result can extend under the IME. Keep both 48 dp actions by its title.
            verticalAlignment = if (shortKeyboard && !selection && !picking) Alignment.Top else Alignment.CenterVertically,
        ) {
            Box {
                FileBadge(entry)
                if (starred) Star(Modifier.align(Alignment.BottomEnd).offset(x = 4.dp, y = 6.dp))
            }
            Column(Modifier.weight(1f).padding(horizontal = SpacingTokens.md, vertical = style.verticalPadding)) {
                MarkedText(
                    title, fallback, primary = true, lines = style.lines,
                    ranges = name.ranges, keepSuffix = !entry.dir,
                )
                if (separateMatch && match.isNotBlank()) {
                    MarkedText(displayText(match), emptyList(), primary = false)
                }
                if (detail.value.isNotEmpty()) {
                    MarkedText(
                        detail.value, emptyList(), primary = false, lines = when {
                            locating -> 3
                            page == Page.FILES -> 2
                            else -> 1
                        },
                        ranges = detail.ranges, sizeRange = detail.sizeRange,
                    )
                }
                if (path.value.isNotEmpty()) MarkedText(
                    path.value, fallback, primary = false, lines = if (location != null) 2 else 1, ranges = path.ranges,
                    parentPrefix = if (locating) parentPrefixToKeep(path.value, entry.root, location) else null,
                )
            }
            if (showCheck) SelectionMark(checked) else if (!picking && !unselectable) {
                if (enlarged) {
                    LargeTypeActions(subject, onLocate, onMenu)
                } else {
                    if (locating) Tool(Icons.Default.FolderOpen, "定位 $subject", onLocate)
                    MenuButton(subject, onMenu)
                }
            }
        }
    }
}

/** Row measures the badge first, then these buttons, leaving the weighted label column
 * its remaining width. Allow an inline pair when at least twelve full-width glyphs fit.
 * Measure the two actual buttons once, without subcomposing every visible file row. */
@Composable
private fun LargeTypeActions(subject: String, locate: () -> Unit, menu: () -> Unit) {
    val nameSize = DensityTokens.current.title.fontSize
    Layout(content = {
        Tool(Icons.Default.FolderOpen, "定位 $subject", locate)
        MenuButton(subject, menu)
    }) { children, constraints ->
        val buttonBounds = constraints.copy(minWidth = 0, minHeight = 0)
        val open = children[0].measure(buttonBounds)
        val more = children[1].measure(buttonBounds)
        val pairWidth = open.width + more.width
        val labelWidth = constraints.maxWidth - pairWidth - 2 * SpacingTokens.md.roundToPx()
        val inline = labelWidth >= 12 * nameSize.toPx()
        val width = constraints.constrainWidth(if (inline) pairWidth else maxOf(open.width, more.width))
        val height = constraints.constrainHeight(if (inline) maxOf(open.height, more.height) else open.height + more.height)
        layout(width, height) {
            if (inline) {
                open.placeRelative(0, (height - open.height) / 2)
                more.placeRelative(open.width, (height - more.height) / 2)
            } else {
                open.placeRelative((width - open.width) / 2, 0)
                more.placeRelative((width - more.width) / 2, open.height)
            }
        }
    }
}

@Composable
private fun MenuButton(title: String, open: () -> Unit, modifier: Modifier = Modifier) {
    IconButton(onClick = open, modifier = modifier) {
        Icon(Icons.Default.MoreVert, "$title 的更多操作", tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun SelectionMark(checked: Boolean, modifier: Modifier = Modifier) {
    Box(modifier.size(48.dp), contentAlignment = Alignment.Center) {
        Icon(
            if (checked) Icons.Outlined.CheckCircleOutline else Icons.Outlined.RadioButtonUnchecked,
            null, tint = if (checked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
        )
    }
}

@Composable
private fun Star(modifier: Modifier) {
    Icon(
        Icons.Default.Star, "已收藏",
        modifier.size(16.dp).background(MaterialTheme.colorScheme.surface, CircleShape),
        tint = Color(0xFFC77D04),
    )
}
