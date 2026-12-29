package com.wangfind.android.index

import com.wangfind.android.model.boundedSearch
import java.time.LocalDate

/** The same aliases drive tokenization, parsing and the visible command list. */
internal enum class QueryField(
    val title: String, val description: String, val example: String, vararg keys: String
) {
    KEYWORD("关键词", "按文件名、拼音或首字母查找。多个词同时匹配，引号保留连续短语。", "毕业 设计"),
    NAME("名称", "限定名称。把“微信”等来源词当文件名查找，连续双引号表示一个引号。", "name:\"毕业 设计\"", "name", "名称"),
    FUZZY("模糊匹配", "字符依次出现即可，中间可以有其他字。也支持拼音、name:~ 和 名称:~。", "~毕计", "~"),
    PATH("路径", "完整路径包含这段文字即可匹配，包含子目录。也可粘贴绝对路径。", "path:Download", "path", "路径"),
    EXT("后缀", "匹配任一扩展名。可用中英文逗号、分号分隔，最多 32 种。", "ext:pdf,docx", "ext", "后缀"),
    TYPE("类型", "限定文件、文件夹或具体的文件分类。", "type:文档", "type", "类型"),
    SOURCE("来源", "按记录的来源筛选。也可直接组合来源和常见后缀，如“微信 zip”。", "source:微信", "source", "来源"),
    SIZE("大小", "按文件字节数比较，单位以 1024 进位。文件夹不参与大小筛选。", "size:>100MB", "size", "大小"),
    DATE("新增日期", "按本地新增时间查找。今天（today）和昨天（yesterday）可单独使用。", "date:今天", "date", "added", "日期"),
    MODIFIED("修改日期", "按本地修改时间查找。支持今天（today）、昨天（yesterday）、指定日期和分钟。", "dm:>=2026-01-01T09:30", "dm", "modified", "修改"),
    STATUS("状态", "仅查看已发现但还未确认写入完成的文件。", "is:pending", "is:pending", "状态:待确认");

    val aliases = keys.toList()
}

internal data class QueryPart(val field: QueryField, val value: String, val raw: String, val index: Int)

internal object QueryComposer {
    val typeOptions = linkedMapOf(
        "文档" to listOf("document", "doc"), "图片" to listOf("image", "photo"),
        "视频" to listOf("video"), "音频" to listOf("audio"), "压缩包" to listOf("archive"),
        "应用" to listOf("apk", "app"), "其他" to listOf("other"),
        "文件" to listOf("file"), "文件夹" to listOf("folder", "dir", "目录")
    )
    val comparisons = listOf("=", ">", ">=", "<", "<=")
    val sizeAliases = linkedMapOf(
        "B" to emptyList(), "KB" to listOf("K", "KiB", "千"), "MB" to listOf("M", "MiB", "兆"),
        "GB" to listOf("G", "GiB"), "TB" to listOf("T", "TiB")
    )
    val sizeUnits = sizeAliases.keys.toList()
    val dateWords = listOf("今天", "昨天", "today", "yesterday")
    val sourceAliases = linkedMapOf(
        "微信" to listOf("wechat"), "QQ" to listOf("qq"), "ChatGPT" to listOf("chatgpt"),
        "蓝牙" to emptyList(), "邮件" to emptyList(), "下载" to emptyList(),
        "浏览器" to emptyList(), "未知" to emptyList()
    )
    val builtinSources = sourceAliases.keys.toList()
    val commonExtensions = listOf(
        "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "md", "csv",
        "zip", "rar", "7z", "tar", "gz", "apk", "jpg", "jpeg", "png", "webp",
        "gif", "mp4", "mkv", "mov", "mp3", "flac", "wav", "m4a", "epub"
    )

    fun parts(text: String): List<QueryPart> = QueryGrammar.terms(text, LocalDate.now()).map { it.part }

    /** Show partial values for a recognized field even before the SQL parser accepts the value. */
    fun prefix(text: String): QueryPart? {
        if (text.lastOrNull()?.isWhitespace() != false) return null
        val words = QueryGrammar.words(text)
        val word = words.lastOrNull() ?: return null
        if (word.quoted) return null
        if (QueryGrammar.fields[word.key] == QueryField.NAME && fold(word.rawValue).startsWith('~')) {
            return QueryPart(QueryField.FUZZY, word.rawValue.drop(1), word.raw, words.lastIndex)
        }
        val field = when {
            word.literal.startsWith("~") -> QueryField.FUZZY
            QueryField.STATUS.aliases.any { it.substringBefore(':') == word.key } -> QueryField.STATUS
            else -> QueryGrammar.fields[word.key] ?: return null
        }
        val value = if (field == QueryField.FUZZY) word.plain.drop(1) else word.rawValue
        return QueryPart(field, value, word.raw, words.lastIndex)
    }

    fun suggestions(text: String): List<QueryField> {
        if (text.lastOrNull()?.isWhitespace() != false) return emptyList()
        prefix(text)?.let { return listOf(it.field) }
        val word = QueryGrammar.words(text).lastOrNull() ?: return emptyList()
        if (word.quoted || word.literal.isBlank()) return emptyList()
        return QueryField.entries.filter { field -> field.aliases.any { it.startsWith(word.literal) } }
    }

    /** A null result means the original text must be kept intact, including at the input limits. */
    fun put(text: String, field: QueryField, value: String, index: Int? = null): String? {
        val today = LocalDate.now()
        // A literal and an implicit source can display the same label, but quotes affect
        // their meaning. Reopening and accepting an unchanged keyword must be lossless.
        if (index != null && field == QueryField.KEYWORD && text == text.boundedSearch()) {
            val term = QueryGrammar.terms(text, today).getOrNull(index)
            if (term?.part?.field == field && term.part.value == value &&
                term.labels.isNotEmpty()) return text
        }
        val term = encode(field, value, today) ?: return null
        return edit(text, index, listOf(term), today)
    }

    /** Closed intervals are two independent predicates, each editable/removable after insertion. */
    fun putRange(
        text: String, field: QueryField, lower: String, upper: String, index: Int? = null
    ): String? {
        if (field != QueryField.DATE && field != QueryField.MODIFIED && field != QueryField.SIZE) return null
        val today = LocalDate.now()
        val lo = encode(field, ">=" + lower.trim(), today) ?: return null
        val hi = encode(field, "<=" + upper.trim(), today) ?: return null
        if (field == QueryField.SIZE) {
            if (checkNotNull(lo.bytes) > checkNotNull(hi.bytes)) return null
        } else if (checkNotNull(lo.bounds).start >= checkNotNull(hi.bounds).next) return null
        return edit(text, index, listOf(lo, hi), today)
    }

    fun remove(text: String, index: Int): String? = edit(text, index, emptyList(), LocalDate.now())

    /** The quick size menu replaces both halves of an earlier range in one edit. */
    fun replaceSizes(text: String, expression: String): String? {
        val today = LocalDate.now()
        val sizes = QueryGrammar.terms(expression, today)
        if (sizes.any { it.part.field != QueryField.SIZE }) return null
        return edit(text, null, sizes, today, removeSizes = true)
    }

    fun completeValue(field: QueryField, partial: String, value: String): String = when (field) {
        QueryField.EXT -> partial.take(partial.indexOfLast { it in ",，;；" } + 1) + value
        QueryField.DATE, QueryField.MODIFIED -> {
            val op = comparisons.filter { fold(partial).startsWith(it) }.maxByOrNull { it.length }
            op?.takeUnless { it == "=" }.orEmpty() + value
        }
        else -> value
    }

    private fun quote(value: String): String = "\"" + value.replace("\"", "\"\"") + "\""

    private fun encode(field: QueryField, input: String, today: LocalDate): QueryGrammar.Term? {
        val value = if (field == QueryField.PATH || field == QueryField.NAME || field == QueryField.KEYWORD ||
            field == QueryField.FUZZY) input else input.trim()
        if (value.isBlank() || '\u0000' in value || value != value.boundedSearch()) return null
        val wrap = value.any { it.isWhitespace() || it == '"' }
        val raw = when (field) {
            QueryField.STATUS -> {
                val normalized = fold(value)
                if (field.aliases.none { normalized == it || normalized == it.substringAfter(':') }) return null
                field.aliases.first()
            }
            QueryField.KEYWORD -> if ('/' in value) "name:" + quote(value) else quote(value)
            // name:~word is an existing fuzzy shortcut. Bare quotes force a literal leading tilde.
            QueryField.NAME -> if (fold(value).startsWith('~')) quote(value) else "name:" + quote(value)
            QueryField.FUZZY -> if (wrap || '/' in value) "name:" + quote("~$value") else "~$value"
            else -> field.aliases.first() + ":" + if (wrap) quote(value) else value
        }
        // Validation uses the exact same grammar as SQL, including dates, units and literal fallbacks.
        val term = QueryGrammar.terms(raw, today).singleOrNull() ?: return null
        val actual = term.part.field
        val names = (field == QueryField.NAME || field == QueryField.KEYWORD) &&
            (actual == QueryField.NAME || actual == QueryField.KEYWORD)
        if (actual != field && !names || term.labels.isNotEmpty() && names) return null
        return term
    }

    private fun edit(
        text: String, index: Int?, replacement: List<QueryGrammar.Term>, today: LocalDate,
        removeSizes: Boolean = false,
    ): String? {
        if ('\u0000' in text) return null
        val terms = QueryGrammar.terms(text, today).toMutableList()
        if (removeSizes) terms.removeAll { it.part.field == QueryField.SIZE }
        if (index != null) {
            if (index !in terms.indices) return null
            terms.removeAt(index)
        }
        terms.addAll(index ?: terms.size, replacement)
        if (terms.size > QueryGrammar.MAX_PARTS) return null
        val spellings = terms.map { it.part.raw }.toMutableList()

        // A removed word can expose an absolute path at the front, or turn “今天 pdf” into
        // a filename search. Re-encode only the affected words and check the whole expression.
        repeat(3) {
            val query = spellings.joinToString(" ")
            val result = QueryGrammar.terms(query, today)
            if (result.size == terms.size) {
                val changed = terms.indices.filterNot { sameMeaning(terms[it], result[it]) }
                if (changed.isEmpty()) return query.takeIf { it == it.boundedSearch() }
                for (i in changed) {
                    val part = terms[i].part
                    spellings[i] = encode(part.field, part.value, today)?.part?.raw ?: return null
                }
            } else {
                // An open quote can consume a following predicate. A manually entered last
                // word at the 24-word cap can contain whitespace even without quotes.
                for (i in terms.indices) {
                    val part = terms[i].part
                    if (i == 0 && part.raw.startsWith('/') || '"' in part.raw || part.raw.any(Char::isWhitespace)) {
                        spellings[i] = encode(part.field, part.value, today)?.part?.raw ?: return null
                    }
                }
            }
        }
        return null
    }

    private fun sameMeaning(expected: QueryGrammar.Term, actual: QueryGrammar.Term): Boolean {
        val field = expected.part.field
        if (field != actual.part.field) return false
        if (field == QueryField.EXT) {
            return expected.labels.ifEmpty { listOf(expected.text) } == actual.labels.ifEmpty { listOf(actual.text) }
        }
        if (field == QueryField.SOURCE) return expected.labels == actual.labels
        return expected.text == actual.text && expected.labels == actual.labels
    }
}
