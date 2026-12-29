package com.wangfind.android.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DataUsage
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import com.wangfind.android.index.QueryComposer
import com.wangfind.android.index.QueryField
import com.wangfind.android.index.QueryGrammar

internal enum class SizeChoice(val label: String, val expression: String) {
    ANY("不限大小", ""),
    SMALL("小于 1 MB", "size:<1MB"),
    MEDIUM("1 MB 至不足 10 MB", "size:>=1MB size:<10MB"),
    LARGE("10 MB 至 100 MB", "size:>=10MB size:<=100MB"),
    HUGE("大于 100 MB", "size:>100MB"),
    GIGABYTE("至少 1 GB", "size:>=1GB"),
}

/** The same words and quoted values that became SQL predicates must drive the quick menu. */
internal class SizeQuery(private val raw: String) {
    private val terms = QueryComposer.parts(raw)
    private val sizes = terms.filter { it.field == QueryField.SIZE }
    val editable = terms.size - sizes.size <= QueryGrammar.MAX_PARTS - 2 &&
        !QueryGrammar.words(raw).any { it.unclosed }
    val active get() = sizes.isNotEmpty()
    private val current = sizes.joinToString(" ") { "size:" + it.value }
    val choice = SizeChoice.entries.firstOrNull { it.expression.equals(current, ignoreCase = true) }

    fun apply(selection: SizeChoice): String {
        if (!editable || selection == choice) return raw
        return QueryComposer.replaceSizes(raw, selection.expression) ?: raw
    }
}

/** The quick filter only needs a label. Plain typing cannot contain a size predicate. */
internal fun activeSizeLabel(query: String): String? {
    if (':' !in query && '：' !in query) return null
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
