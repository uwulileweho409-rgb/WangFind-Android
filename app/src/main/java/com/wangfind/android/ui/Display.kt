package com.wangfind.android.ui

import com.wangfind.android.model.Entry
import com.wangfind.android.model.MatchHints
import com.wangfind.android.model.Page
import com.wangfind.android.model.Sort
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal val kinds = listOf("文档", "图片", "视频", "音频", "压缩包", "应用", "其他")
internal val sources = listOf("下载", "浏览器", "微信", "QQ", "ChatGPT", "邮件", "蓝牙", "未知")

internal val Sort.title: String
    get() = when (this) {
        Sort.NEWEST -> "新增时间"
        Sort.MODIFIED -> "修改时间"
        Sort.NAME -> "名称"
        Sort.SIZE -> "大小"
        Sort.TYPE -> "类型"
    }

// Files is ordered by the filesystem clock even for a restored NEWEST
// preference. The header, visible choices and checkmark share one mapping.
internal fun Sort.displayOrderFor(page: Page): Sort =
    if (page == Page.FILES && this == Sort.NEWEST) Sort.MODIFIED else this

internal fun Sort.titleFor(page: Page): String =
    if (page == Page.FAVORITES && this == Sort.NEWEST) "收藏顺序" else displayOrderFor(page).title

private val units = arrayOf("B", "KB", "MB", "GB", "TB", "PB", "EB")

internal fun bytes(value: Long): String {
    if (value < 0L) return "未知大小"
    var number = value.toDouble()
    var unit = 0
    while (number >= 1024 && unit < units.lastIndex) {
        number /= 1024.0
        unit++
    }
    val count = if (number % 1.0 == 0.0 || number >= 100.0) {
        String.format(Locale.ROOT, "%.0f", number)
    } else {
        String.format(Locale.ROOT, "%.1f", number)
    }
    return "$count ${units[unit]}"
}

private val FullDate = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss", Locale.CHINA)
private val YearDate = DateTimeFormatter.ofPattern("uuuu-MM-dd", Locale.CHINA)
private val MonthDate = DateTimeFormatter.ofPattern("M月d日", Locale.CHINA)
private val ClockTime = DateTimeFormatter.ofPattern("HH:mm", Locale.CHINA)

internal fun dateText(time: Long, detailed: Boolean = false): String {
    if (time <= 0) return "未知时间"
    val zone = ZoneId.systemDefault()
    val at = Instant.ofEpochMilli(time).atZone(zone)
    if (detailed) return at.format(FullDate)
    val today = LocalDate.now(zone)
    val day = at.toLocalDate()
    return when {
        day == today -> at.format(ClockTime)
        day == today.minusDays(1) -> "昨天 ${at.format(ClockTime)}"
        day.year == today.year -> at.format(MonthDate)
        else -> at.format(YearDate)
    }
}

// Display control characters visibly, including direction overrides that can disguise a suffix.
// Keep the raw value intact for file operations and explicit copy actions.
internal fun displayText(value: String): String {
    if (value.none(::isUnsafeControl)) return value
    return buildString {
        for (c in value) when {
            isUnsafeControl(c) -> append(escaped(c))
            else -> append(c)
        }
    }
}

private fun escaped(c: Char) = "⟨U+${c.code.toString(16).uppercase().padStart(4, '0')}⟩"

private fun isUnsafeControl(c: Char): Boolean =
    c.isISOControl() || c == '\u061c' || c == '\u200b' || c in '\u200e'..'\u200f' ||
        c in '\u2028'..'\u202e' || c in '\u2066'..'\u2069' || c == '\ufeff'

internal data class HighlightLabel(val value: String, val ranges: List<IntRange> = emptyList())

/** All offsets are UTF-16 code units. Preserve offsets after escaping directional controls. */
internal fun highlightLabel(raw: String, marks: List<IntRange>): HighlightLabel {
    if (marks.isEmpty() || raw.isEmpty()) return HighlightLabel(displayText(raw))
    val offsets = if (raw.any(::isUnsafeControl)) IntArray(raw.length + 1) else null
    val safe = if (offsets == null) raw else buildString {
        for ((i, c) in raw.withIndex()) {
            if (isUnsafeControl(c)) append(escaped(c)) else append(c)
            offsets[i + 1] = length
        }
    }
    fun splitsPair(at: Int) = at in 1 until raw.length &&
        raw[at].isLowSurrogate() && raw[at - 1].isHighSurrogate()
    val visible = marks.asSequence().take(96).mapNotNull { mark ->
        if (mark.isEmpty() || mark.first !in raw.indices || mark.last !in raw.indices) return@mapNotNull null
        var left = mark.first
        var right = mark.last + 1
        if (splitsPair(left)) left--
        if (splitsPair(right)) right++
        (offsets?.get(left) ?: left) until (offsets?.get(right) ?: right)
    }.distinct().toList()
    return HighlightLabel(safe, visible)
}

private fun List<IntRange>.window(start: Int, end: Int, length: Int): List<IntRange> =
    asSequence().take(96).mapNotNull {
        if (it.isEmpty() || it.first < 0 || it.last >= length || it.last < start || it.first >= end) null
        else (it.first.coerceAtLeast(start) - start)..(it.last.coerceAtMost(end - 1) - start)
    }.toList()

internal fun Entry.nameLabel(hints: MatchHints?): HighlightLabel {
    if (hints == null) return HighlightLabel(displayText(name))
    val inPath = if (hints.pathRanges.isNotEmpty() && path.endsWith("/$name")) {
        hints.pathRanges.window(path.length - name.length, path.length, path.length)
    } else emptyList()
    return highlightLabel(name, hints.nameRanges + inPath)
}

internal fun Entry.parentLabel(hints: MatchHints?, location: LocationLabel? = null): HighlightLabel {
    val parent = path.substringBeforeLast('/', missingDelimiterValue = "")
    val marks = hints?.pathRanges.orEmpty()
    if (location != null) {
        // Preserve any matched fragment of a volume or shared ancestor.
        val skip = location.skip.coerceIn(0, parent.length)
        if (marks.any { it.first in 0 until skip }) {
            return highlightLabel(parent, marks.window(0, parent.length, path.length))
        }
        val prefix = displayText(location.prefix)
        val label = highlightLabel(parent.substring(skip), marks.window(skip, parent.length, path.length))
        if (prefix.isEmpty()) return label
        return HighlightLabel(prefix + label.value, label.ranges.map {
            (it.first + prefix.length)..(it.last + prefix.length)
        })
    }
    val prefix = root.trimEnd('/') + "/"
    val skip = if (root.isNotBlank() && parent.startsWith(prefix) && marks.none { it.first < prefix.length }) {
        prefix.length
    } else 0
    return highlightLabel(parent.substring(skip), marks.window(skip, parent.length, path.length))
}

/** Leave dotfiles and unsupported suffixes intact. Never infer the real file type from this label. */
internal fun extensionOffset(label: String): Int {
    val dot = label.lastIndexOf('.')
    if (dot <= 0 || label.length - dot !in 2..10) return -1
    return if ((dot + 1 until label.length).all { label[it].isLetterOrDigit() }) dot else -1
}

private val words = Regex("\"([^\"]+)\"|(\\S+)")

internal fun visibleTerms(query: String): List<String> =
    words.findAll(query.take(1024)).mapNotNull { match ->
        val term = match.value.trim('"')
        when {
            term.startsWith("ext:", ignoreCase = true) -> term.drop(4)
            term.startsWith("path:", ignoreCase = true) -> term.drop(5)
            term.startsWith("name:", ignoreCase = true) -> term.drop(5)
            term.startsWith("source:", ignoreCase = true) -> term.drop(7)
            ':' in term || term == "今天" || term == "昨天" -> null
            else -> term
        }?.trim('"', '*', '~')?.takeIf { it.isNotBlank() }
    }.distinct().take(12).toList()
