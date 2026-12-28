package com.wangfind.android.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DataUsage
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable

internal enum class SizeChoice(val label: String, val expression: String) {
    ANY("不限大小", ""),
    SMALL("小于 1 MB", "size:<1MB"),
    MEDIUM("1 MB 至不足 10 MB", "size:>=1MB size:<10MB"),
    LARGE("10 MB 至 100 MB", "size:>=10MB size:<=100MB"),
    HUGE("大于 100 MB", "size:>100MB"),
    GIGABYTE("至少 1 GB", "size:>=1GB"),
}

private val sizeToken = Regex(
    """(?:size|大小):(?:>=|<=|>|<|=)?\d{1,20}(?:\.\d{1,8})?(?:[kmgt]i?b?|b|[千兆])?""",
    RegexOption.IGNORE_CASE,
)

/** Presets edit only complete, unquoted size predicates. Keep the rest of the user's query verbatim. */
internal class SizeQuery(private val raw: String) {
    private val spans = mutableListOf<IntRange>()
    val editable: Boolean
    val active get() = spans.isNotEmpty()
    val choice: SizeChoice?

    init {
        var inQuote = false
        var from = -1
        var words = 0
        for (i in 0..raw.length) {
            if (i == raw.length || (!inQuote && raw[i].isWhitespace())) {
                if (from >= 0) {
                    words++
                    if (sizeToken.matches(raw.substring(from, i))) spans += from until i
                }
                from = -1
            } else {
                if (from < 0) from = i
                if (raw[i] == '"') inQuote = !inQuote
            }
        }
        // The index accounts for at most 24 words. Leave room for a two-sided range.
        editable = !inQuote && words - spans.size <= 22
        val current = spans.joinToString(" ") { raw.substring(it) }
        choice = SizeChoice.entries.firstOrNull { it.expression.equals(current, ignoreCase = true) }
    }

    fun apply(selection: SizeChoice): String {
        if (!editable || selection == choice) return raw
        val result = StringBuilder(raw)
        for (span in spans.asReversed()) {
            val end = span.last + 1
            val stop = if (end < result.length && result[end].isWhitespace()) end + 1 else end
            result.delete(span.first, stop)
        }
        val rest = result.toString().trim()
        return listOf(rest, selection.expression).filter(String::isNotBlank).joinToString(" ")
    }
}

/** The quick filter only needs a label. Plain typing cannot contain a size predicate. */
internal fun activeSizeLabel(query: String): String? {
    if (':' !in query) return null
    val size = SizeQuery(query)
    return if (size.active) size.choice?.label ?: "自定大小" else null
}

@Composable
internal fun SizeOptions(query: SizeQuery, apply: (String) -> Unit) {
    Section("文件大小")
    if (!query.editable) {
        Hint("请先补全双引号或缩短搜索词，再选择大小范围。")
        return
    }
    if (query.active && query.choice == null) {
        Hint("选择范围会替换搜索框中已有的大小条件。其他关键词将保留。")
    }
    SizeChoice.entries.forEach { choice ->
        Option(
            Icons.Default.DataUsage, choice.label,
            trailing = {
                if (choice == query.choice) {
                    Icon(Icons.Default.Check, "已选择", tint = MaterialTheme.colorScheme.primary)
                }
            },
        ) { apply(query.apply(choice)) }
    }
    Hint("也可在搜索框中输入 size:>5MB 或 size:<=1GB。")
}
