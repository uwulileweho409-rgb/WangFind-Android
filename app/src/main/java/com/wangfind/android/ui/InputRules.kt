package com.wangfind.android.ui

import com.wangfind.android.model.Entry
import com.wangfind.android.model.Filter
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal val dateOptions = listOf("刚刚", "今天", "昨天", "最近三天", "最近七天", "最近三十天")

internal fun Filter.period(
    label: String,
    now: Instant = Instant.now(),
    zone: ZoneId = ZoneId.systemDefault(),
): Filter {
    val day = now.atZone(zone).toLocalDate()
    return when (label) {
        "刚刚" -> copy(
            label = label, from = now.minusSeconds(600).toEpochMilli(), until = now.toEpochMilli() + 1,
        )
        "今天" -> calendarRange(day, day, label, zone)
        "昨天" -> calendarRange(day.minusDays(1), day.minusDays(1), label, zone)
        "最近三天" -> calendarRange(day.minusDays(2), day, label, zone)
        "最近七天" -> calendarRange(day.minusDays(6), day, label, zone)
        "最近三十天" -> calendarRange(day.minusDays(29), day, label, zone)
        else -> copy(label = "", from = 0, until = Long.MAX_VALUE)
    }
}

internal fun Filter.calendarRange(
    first: LocalDate,
    last: LocalDate,
    label: String = "自定义",
    zone: ZoneId = ZoneId.systemDefault(),
): Filter {
    require(!last.isBefore(first))
    return copy(
        label = label, from = first.atStartOfDay(zone).toInstant().toEpochMilli(),
        until = last.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli(),
    )
}

internal fun nameError(name: String): String? = when {
    name.isBlank() -> "请输入名称"
    name == "." || name == ".." -> "不能使用 . 或 .."
    name != name.trim() -> "首尾不能有空格"
    name.equals(".wangfind-trash", true) || name.startsWith(".wangfind-work-", true) -> "此名称由望寻保留"
    name.any { it in """/\:*?"<>|""" } -> "名称中含有不支持的符号"
    displayText(name) != name -> "名称中包含不可见的控制字符"
    name.toByteArray(Charsets.UTF_8).size > 255 -> "名称超过 255 字节，请缩短"
    else -> null
}

internal fun baseName(name: String) =
    name.substringBeforeLast('.').ifBlank { name }

internal fun toggleSelection(
    selected: Set<String>,
    path: String,
    multiple: Boolean,
): Set<String> = when {
    path in selected -> selected - path
    multiple -> selected + path
    else -> setOf(path)
}

internal fun eligiblePaths(items: List<Entry>, picking: Boolean): Set<String> =
    items.asSequence().filter { !picking || it.canAttach() }.map { it.path }.toSet()

internal fun Entry.canAttach(): Boolean = !dir && !pending && !incompatible

internal const val MAX_SELECTION = 2000

/** Eligibility by mode alone may include downloads still being written in a browser. */
internal fun actionablePaths(items: List<Entry>, picking: Boolean): Set<String> =
    eligiblePaths(if (picking) items else items.filterNot(Entry::pending), picking)

internal fun pathTrail(path: String, roots: Map<String, String>): List<Pair<String, String>> {
    if (path.startsWith("content://")) return listOf(path to (roots[path] ?: displayText(path)))
    val root = roots.keys.filter { path == it || path.startsWith(it.trimEnd('/') + "/") }
        .maxByOrNull { it.length }
    var current = root?.trimEnd('/') ?: ""
    val result = mutableListOf<Pair<String, String>>()
    if (root != null) result += root to displayText(roots.getValue(root))
    for (segment in path.removePrefix(current).split('/').filter(String::isNotBlank)) {
        current += "/$segment"
        result += current to displayText(segment)
    }
    return result
}
