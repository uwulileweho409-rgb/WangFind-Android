package com.wangfind.android.index

import com.wangfind.android.model.Sort
import com.wangfind.android.storage.FileFacts
import com.wangfind.android.storage.SourceRules
import java.math.RoundingMode
import java.time.DateTimeException
import java.time.LocalDate
import java.time.ZoneId

/** The UI must use the same quote and absolute-path rules as the SQL planner. */
fun isPendingQuery(query: String): Boolean = SearchQuery.requestsPending(query)

internal enum class MatchField { TEXT, PATH, EXTENSION, SOURCE }

internal data class MatchTerm(
    val field: MatchField,
    val value: String,
    val fuzzy: Boolean = false,
    val alternateSource: String? = null
)

/** Generated clauses contain only fixed SQL and parameter markers. */
internal data class SearchQuery(
    val clauses: List<String>,
    val values: List<String>,
    val match: String,
    val hints: List<MatchTerm>,
    val pendingOnly: Boolean = false,
    val sizePredicates: List<SizePredicate> = emptyList(),
    val numericGrams: Boolean = false
) {
    companion object {
        // A wildcard must never bridge the filename and a pronunciation alias.
        // Bind the escaped pattern once, even when the row contains two aliases.
        private const val CUT = "instr(search_key,char(31))"
        private const val TAIL = "substr(search_key,$CUT+1)"
        private const val CUT2 = "instr($TAIL,char(31))"
        private const val FUZZY = "EXISTS (SELECT 1 FROM (SELECT ? AS pat) WHERE " +
            "CASE WHEN $CUT=0 THEN search_key LIKE pat ESCAPE '!' ELSE " +
            "substr(search_key,1,$CUT-1) LIKE pat ESCAPE '!' OR " +
            "substr($TAIL,1,$CUT2-1) LIKE pat ESCAPE '!' OR " +
            "substr($TAIL,$CUT2+1) LIKE pat ESCAPE '!' END)"
        private val sizes = Regex("""^(>=|<=|>|<|=)?(\d{1,20}(?:\.\d{1,8})?)\s*([kmgt]?i?b?|[千兆])$""")
        private val dates = Regex("""^(>=|<=|>|<|=)?(\d{4}-\d{2}-\d{2}|today|yesterday|今天|昨天)$""")
        private val builtinApps = mapOf(
            "微信" to "微信", "wechat" to "微信", "qq" to "QQ", "chatgpt" to "ChatGPT",
            "蓝牙" to "蓝牙", "邮件" to "邮件", "下载" to "下载", "浏览器" to "浏览器", "未知" to "未知"
        )
        private val dateWords = setOf("今天", "昨天", "today", "yesterday")
        private val pendingTerms = setOf("is:pending", "状态:待确认")
        private val operators = setOf(
            "name", "名称", "ext", "后缀", "type", "类型", "source", "来源", "size", "大小",
            "date", "added", "日期", "dm", "modified", "修改", "path", "路径"
        )
        private val maxBytes = Long.MAX_VALUE.toBigDecimal()
        private val preciseReal = (1L shl 53).toBigDecimal()
        private val commonExtensions = setOf(
            "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "md", "csv",
            "zip", "rar", "7z", "tar", "gz", "apk", "jpg", "jpeg", "png", "webp",
            "gif", "mp4", "mkv", "mov", "mp3", "flac", "wav", "m4a", "epub"
        )
        private val kinds = mapOf(
            "document" to "文档", "doc" to "文档", "image" to "图片", "photo" to "图片",
            "video" to "视频", "audio" to "音频", "archive" to "压缩包", "apk" to "应用",
            "app" to "应用", "other" to "其他"
        )

        fun requestsPending(query: String): Boolean = '\u0000' !in query &&
            words(query.trim()).any { (word, quoted) -> !quoted && fold(word) in pendingTerms }

        fun parse(
            query: String,
            zone: ZoneId = ZoneId.systemDefault(),
            today: LocalDate = LocalDate.now(zone)
        ): SearchQuery {
            val parts = ArrayList<String>()
            val args = ArrayList<String>()
            val tokens = linkedSetOf<String>()
            val hints = ArrayList<MatchTerm>()
            var pendingOnly = false
            var numericGrams = false
            val sizePredicates = ArrayList<SizePredicate>()
            fun add(sql: String, vararg values: String) {
                parts.add(sql)
                args.addAll(values)
            }

            fun path(raw: String, normalized: String) {
                hints.add(MatchTerm(MatchField.PATH, normalized))
                // Android SQLite lower() only folds ASCII. Keep the actual spelling
                // alongside the normalized alternative for pasted full-width paths.
                if (raw != normalized && raw.any { it.code > 127 }) {
                    add("(instr(lower(path),?)>0 OR instr(lower(path),lower(?))>0)", normalized, raw)
                } else {
                    add("instr(lower(path),?)>0", normalized)
                }
            }

            fun date(column: String, raw: String): Boolean {
                val m = dates.matchEntire(raw) ?: return false
                val day = try {
                    when (val d = m.groupValues[2]) {
                        "today", "今天" -> today
                        "yesterday", "昨天" -> today.minusDays(1)
                        else -> LocalDate.parse(d)
                    }
                } catch (_: DateTimeException) {
                    return false
                }
                val start = day.atStartOfDay(zone).toInstant().toEpochMilli().toString()
                val next = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli().toString()
                when (m.groupValues[1]) {
                    ">" -> add("$column>=?", next)
                    ">=" -> add("$column>=?", start)
                    "<" -> add("$column<?", start)
                    "<=" -> add("$column<?", next)
                    else -> add("($column>=? AND $column<?)", start, next)
                }
                return true
            }

            fun size(raw: String): Boolean {
                val m = sizes.matchEntire(raw) ?: return false
                val amount = m.groupValues[2].toBigDecimalOrNull() ?: return false
                val factor = when (m.groupValues[3]) {
                    "", "b" -> 1L
                    "k", "kb", "kib", "千" -> 1L shl 10
                    "m", "mb", "mib", "兆" -> 1L shl 20
                    "g", "gb", "gib" -> 1L shl 30
                    "t", "tb", "tib" -> 1L shl 40
                    else -> return false
                }
                // The operator comes from a closed five-element regex alternation.
                val op = m.groupValues[1].ifEmpty { "=" }
                val bytes = amount.multiply(factor.toBigDecimal())
                if (bytes > maxBytes) {
                    add(if (op == "<" || op == "<=") "dir=0" else "0")
                    return true
                }
                // Android binds selection arguments as text. Fractional numeric text
                // goes through SQLite REAL affinity and can cross a byte boundary.
                val exact = bytes.stripTrailingZeros()
                val bound = when {
                    exact.scale() <= 0 -> if (bytes <= preciseReal) bytes else exact
                    op == "<" || op == ">=" -> bytes.setScale(0, RoundingMode.CEILING)
                    op == ">" || op == "<=" -> bytes.setScale(0, RoundingMode.FLOOR)
                    else -> {
                        add("0")
                        return true
                    }
                }
                val condition = SizePredicate("size$op?", bound.toPlainString())
                sizePredicates.add(condition)
                add("(dir=0 AND ${condition.sql})", condition.value)
                return true
            }

            // Match exact stored display labels, not lowercased labels accidentally produced
            // by parsing. Keep legacy shortcuts, and allow explicit source:"App Name".
            val configured = SourceRules.snapshot().map { it.label }.distinct().groupBy(::fold)
            val visible by lazy { FileFacts.visibleAppLabelsSnapshot().values.distinct().groupBy(::fold) }
            fun sources(value: String, includeVisible: Boolean = false): List<String> =
                (listOfNotNull(builtinApps[value]) + configured[value].orEmpty() +
                    if (includeVisible) visible[value].orEmpty() else emptyList())
                    .distinct().take(16)
            fun sourceClause(labels: List<String>) = if (labels.size == 1) "source=?"
                else "source IN (${marks(labels.size)})"
            fun addSources(labels: List<String>) {
                add(sourceClause(labels), *labels.toTypedArray())
                labels.forEach { hints.add(MatchTerm(MatchField.SOURCE, it)) }
            }

            val input = words(query.trim())
            // Natural combinations such as “今天 pdf” and “微信 zip” mean a
            // file extension in a time/source context. Quotes force a filename.
            val natural = input.any { (word, quoted) ->
                val term = fold(word)
                !quoted && (sources(term).isNotEmpty() || term in dateWords ||
                    term.startsWith("date:") || term.startsWith("source:"))
            } && input.any { (word, quoted) -> !quoted && fold(word) in commonExtensions }
            for ((raw, quoted) in input) {
                val literal = fold(raw)
                if (literal.isEmpty()) continue
                if (!quoted && literal in pendingTerms) {
                    pendingOnly = true
                    continue
                }
                val field = if (quoted) "" else literal.substringBefore(':', "")
                val value = literal.substringAfter(':', "")
                if (value.isNotEmpty()) {
                    when (field) {
                        "ext", "后缀" -> {
                            val exts = value.split(',', ';', '，', '；')
                                .map { it.removePrefix(".").trim() }.filter { it.isNotEmpty() }.distinct()
                            if (exts.size in 1..32) {
                                add("(dir=0 AND ext IN (${marks(exts.size)}))", *exts.toTypedArray())
                                exts.forEach { hints.add(MatchTerm(MatchField.EXTENSION, it)) }
                                continue
                            }
                        }
                        "type", "类型" -> {
                            when (value) {
                                "file", "文件" -> add("dir=0")
                                "folder", "dir", "文件夹", "目录" -> add("dir=1")
                                else -> add("kind=?", kinds[value] ?: value)
                            }
                            continue
                        }
                        "source", "来源" -> {
                            val separator = raw.indexOfAny(charArrayOf(':', '：'))
                            val actual = raw.substring(separator + 1).trim()
                            val candidates = sources(value, includeVisible = true)
                            // Exact spelling disambiguates configured case variants. Unknown
                            // labels can still be pasted exactly from an indexed source badge.
                            val labels = if (actual in candidates) listOf(actual)
                                else candidates.ifEmpty { listOf(actual, value).distinct() }
                            addSources(labels)
                            continue
                        }
                        "size", "大小" -> if (size(value)) continue
                        "date", "added", "日期" -> if (date("event_time", value)) continue
                        "dm", "modified", "修改" -> if (date("modified", value)) continue
                        "path", "路径" -> {
                            val separator = raw.indexOfAny(charArrayOf(':', '：'))
                            path(raw.substring(separator + 1), value)
                            continue
                        }
                    }
                }
                if (!quoted && natural && literal in commonExtensions) {
                    add("(dir=0 AND ext=?)", literal)
                    hints.add(MatchTerm(MatchField.EXTENSION, literal))
                    continue
                }
                if (!quoted && literal in dateWords) {
                    date("event_time", literal)
                    continue
                }
                val named = (field == "name" || field == "名称") && value.isNotEmpty()
                val term = if (named) value else literal
                if (!named && '/' in term) {
                    path(raw, term)
                    continue
                }
                val candidates = if (!quoted && !named) sources(term) else emptyList()
                if (candidates.isNotEmpty()) {
                    // An app-name query also matches a real filename containing that word.
                    if (natural) addSources(candidates) else {
                        add("(${sourceClause(candidates)} OR instr(search_key,?)>0)",
                            *(candidates + term).toTypedArray())
                        candidates.forEach { hints.add(MatchTerm(MatchField.TEXT, term, alternateSource = it)) }
                    }
                    continue
                }
                val fuzzy = !quoted && term.startsWith('~') && term.length > 1
                val needle = if (fuzzy) term.drop(1) else term
                hints.add(MatchTerm(MatchField.TEXT, needle, fuzzy = fuzzy))
                if (fuzzy) {
                    add(FUZZY, fuzzyPattern(needle))
                } else {
                    add("instr(search_key,?)>0", needle)
                }
                val grams = Grams.plan(needle, fuzzy)
                tokens.addAll(grams.terms)
                numericGrams = numericGrams || grams.numericSelection
            }
            return SearchQuery(parts, args, tokens.take(16).joinToString(" "), hints.distinct(),
                pendingOnly, sizePredicates, numericGrams)
        }

        private fun fuzzyPattern(text: String): String = buildString {
            append('%')
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                if (cp == '!'.code || cp == '%'.code || cp == '_'.code) append('!')
                appendCodePoint(cp)
                append('%')
                i += Character.charCount(cp)
            }
        }

        /**
         * Preserve apostrophes and backslashes literally. An unfinished double-quoted
         * phrase is still a useful query while typing. Keep SQL variable use bounded.
         */
        private fun words(raw: String): List<Pair<String, Boolean>> {
            val result = mutableListOf<Pair<String, Boolean>>()
            val word = StringBuilder()
            var inQuotes = false
            var quoted = false
            fun emit() {
                if (word.isNotEmpty()) result.add(word.toString() to quoted)
                quoted = false
                word.setLength(0)
            }
            var i = 0
            if (raw.startsWith('/')) {
                // A separately pasted absolute path is one term, even when an
                // intermediate directory contains several words. Explicit operators
                // after it still split the query. Quotes can disambiguate both cases.
                while (i < raw.length) {
                    if (!raw[i].isWhitespace()) {
                        i++
                        continue
                    }
                    val space = i
                    while (i < raw.length && raw[i].isWhitespace()) i++
                    val next = i
                    while (i < raw.length && !raw[i].isWhitespace()) i++
                    val token = fold(raw.substring(next, i))
                    if (token in pendingTerms || token.startsWith('"') || token.startsWith('~') ||
                        token.substringBefore(':', "") in operators) {
                        i = space
                        break
                    }
                }
                result.add(raw.substring(0, i) to false)
            }
            while (i < raw.length) {
                val c = raw[i++]
                when {
                    c == '"' && inQuotes -> {
                        if (raw.getOrNull(i) == '"') {
                            word.append('"')
                            i++
                        } else inQuotes = false
                    }
                    c == '"' && (word.isEmpty() ||
                        (word.last() == ':' || word.last() == '：') &&
                            fold(word.dropLast(1).toString()) in operators) -> {
                        if (word.isEmpty()) quoted = true
                        inQuotes = true
                    }
                    c.isWhitespace() && !inQuotes && result.size < 23 -> emit()
                    else -> word.append(c)
                }
            }
            emit()
            return result
        }
    }
}

internal fun marks(n: Int) = List(n) { "?" }.joinToString(",")

internal val Sort.sql: String get() = when (this) {
    Sort.NEWEST -> "event_time DESC,id DESC"
    Sort.MODIFIED -> "modified DESC,id DESC"
    Sort.NAME -> "name COLLATE NOCASE,id"
    Sort.SIZE -> "size DESC,id DESC"
    Sort.TYPE -> "kind,ext,name COLLATE NOCASE,id"
}
