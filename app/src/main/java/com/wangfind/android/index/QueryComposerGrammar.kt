package com.wangfind.android.index

import com.wangfind.android.storage.FileFacts
import com.wangfind.android.storage.SourceRules
import java.math.BigDecimal
import java.time.DateTimeException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/** One lexical pass serves manual search, suggestions, chip editing and the SQL planner. */
internal object QueryGrammar {
    const val MAX_PARTS = 24
    val fields = buildMap {
        for (field in QueryField.entries) {
            if (field == QueryField.STATUS || field == QueryField.FUZZY) continue
            field.aliases.forEach { put(it, field) }
        }
    }
    private val pending = QueryField.STATUS.aliases.toSet()
    private val types = aliases(QueryComposer.typeOptions)
    private val builtinApps = aliases(QueryComposer.sourceAliases)
    private fun aliases(options: Map<String, List<String>>) = buildMap {
        for ((canonical, synonyms) in options) {
            put(fold(canonical), canonical)
            for (name in synonyms) put(fold(name), canonical)
        }
    }

    // Only these five comparisons can enter the SQL planner.
    private val op = "(" + QueryComposer.comparisons.sortedByDescending { it.length }.joinToString("|") + ")?"
    private val sizes = Regex(op + """(\d{1,20}(?:\.\d{1,8})?)\s*([a-z千兆]*)""")
    private val factors = buildMap {
        QueryComposer.sizeAliases.entries.forEachIndexed { i, (unit, aliases) ->
            for (name in aliases + unit) put(fold(name), 1L shl (10 * i))
        }
        put("", 1L)
    }
    private val dates = Regex(op + """(\d{4}-\d{2}-\d{2}(?:t\d{2}:\d{2})?|""" +
        QueryComposer.dateWords.joinToString("|") + ")")

    /** Equal means the selected calendar day or wall-clock minute, including its last millisecond. */
    data class DateBounds(val start: Long, val next: Long)

    private fun bounds(raw: String, today: LocalDate, zone: ZoneId): DateBounds? {
        return try {
            if (':' in raw) {
                val minute = LocalDateTime.parse(raw.replace('t', 'T'))
                // A gap is not a valid local appointment. For a repeated minute choose the earlier offset.
                val offset = zone.rules.getValidOffsets(minute).firstOrNull() ?: return null
                val start = minute.toInstant(offset).toEpochMilli()
                DateBounds(start, start + 60_000L)
            } else {
                val day = when (raw) {
                    "today", "今天" -> today
                    "yesterday", "昨天" -> today.minusDays(1)
                    else -> LocalDate.parse(raw)
                }
                DateBounds(day.atStartOfDay(zone).toInstant().toEpochMilli(),
                    day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli())
            }
        } catch (_: DateTimeException) {
            null
        }
    }

    data class Word(val raw: String, val plain: String, val quoted: Boolean, val unclosed: Boolean = false) {
        val literal = fold(plain)
        val key = if (quoted) "" else literal.substringBefore(':', "")
        val rawValue get() = plain.substring(plain.indexOfAny(charArrayOf(':', '：')) + 1)
        val isPending get() = !quoted && literal in pending
    }

    /** Values remain separate from the user's exact spelling and from generated SQL. */
    data class Term(
        val part: QueryPart,
        val text: String,
        val labels: List<String> = emptyList(),
        val op: String = "=",
        val bounds: DateBounds? = null,
        val bytes: BigDecimal? = null
    )

    fun terms(query: String, today: LocalDate, zone: ZoneId = ZoneId.systemDefault()): List<Term> {
        val input = words(query)
        if (input.isEmpty()) return emptyList()
        val configured = SourceRules.snapshot().map { it.label }.distinct().groupBy(::fold)
        val visible by lazy { FileFacts.visibleAppLabelsSnapshot().values.distinct().groupBy(::fold) }
        fun sources(value: String, includeVisible: Boolean = false): List<String> =
            (listOfNotNull(builtinApps[value]) + configured[value].orEmpty() +
                if (includeVisible) visible[value].orEmpty() else emptyList())
                .distinct().take(16)

        // Preserve legacy contextual shortcuts. Bare extensions only act as filters
        // next to a source or a date. Quoted words never supply that context.
        val natural = input.any { !it.quoted && it.literal in QueryComposer.commonExtensions } &&
            input.any { !it.quoted && (sources(it.literal).isNotEmpty() || it.literal in QueryComposer.dateWords ||
                it.literal.startsWith("date:") || it.literal.startsWith("source:")) }
        return input.mapIndexed { index, word ->
            val literal = word.literal
            val field = fields[word.key]
            val value = literal.substringAfter(':', "")
            fun part(kind: QueryField, content: String = word.rawValue) = QueryPart(kind, content, word.raw, index)
            fun date(kind: QueryField, raw: String, original: String): Term? {
                val match = dates.matchEntire(raw) ?: return null
                val span = bounds(match.groupValues[2], today, zone) ?: return null
                return Term(part(kind, original), raw, op = match.groupValues[1].ifEmpty { "=" }, bounds = span)
            }
            if (word.isPending) return@mapIndexed Term(part(QueryField.STATUS), "pending")
            if (value.isNotEmpty()) {
                when (field) {
                    QueryField.EXT -> {
                        val exts = value.split(',', ';', '，', '；')
                            .map { it.trim().removePrefix(".").trim() }.filter { it.isNotEmpty() }.distinct()
                        if (exts.size in 1..32) return@mapIndexed Term(part(field), value, exts)
                    }
                    QueryField.TYPE -> return@mapIndexed Term(part(field), types[value] ?: value)
                    QueryField.SOURCE -> {
                        // Prefer exact case when two configured labels fold to the same spelling.
                        val actual = word.rawValue.trim()
                        val candidates = sources(value, includeVisible = true)
                        val labels = if (actual in candidates) listOf(actual)
                            else candidates.ifEmpty { listOf(actual, value).distinct() }
                        return@mapIndexed Term(part(field, actual), value, labels)
                    }
                    QueryField.SIZE -> {
                        val m = sizes.matchEntire(value)
                        val factor = m?.let { factors[it.groupValues[3]] }
                        val amount = m?.groupValues?.get(2)?.toBigDecimalOrNull()
                        if (m != null && factor != null && amount != null) {
                            val bytes = amount.multiply(factor.toBigDecimal())
                            return@mapIndexed Term(part(field), value, op = m.groupValues[1].ifEmpty { "=" }, bytes = bytes)
                        }
                    }
                    QueryField.DATE, QueryField.MODIFIED ->
                        date(field, value, word.rawValue)?.let { return@mapIndexed it }
                    QueryField.PATH -> return@mapIndexed Term(part(field), value)
                    else -> Unit
                }
            }
            if (!word.quoted && natural && literal in QueryComposer.commonExtensions)
                return@mapIndexed Term(part(QueryField.EXT, word.plain), literal)
            if (!word.quoted && literal in QueryComposer.dateWords)
                date(QueryField.DATE, literal, word.plain)?.let { return@mapIndexed it }

            val named = field == QueryField.NAME && value.isNotEmpty()
            val text = if (named) value else literal
            val original = if (named) word.rawValue else word.plain
            if (!named && '/' in text) return@mapIndexed Term(part(QueryField.PATH, original), text)
            val candidates = if (!word.quoted && !named) sources(text) else emptyList()
            when {
                candidates.isNotEmpty() -> Term(
                    part(if (natural) QueryField.SOURCE else QueryField.KEYWORD, original), text, candidates
                )
                !word.quoted && text.startsWith('~') && text.length > 1 ->
                    Term(part(QueryField.FUZZY, original.drop(1)), text.drop(1))
                else -> Term(part(if (named) QueryField.NAME else QueryField.KEYWORD, original), text)
            }
        }
    }

    /**
     * Preserve apostrophes and backslashes literally. An unfinished double-quoted
     * phrase is still a useful query while typing. Keep SQL variable use bounded.
     */
    fun words(query: String): List<Word> {
        val raw = query.trim()
        val result = mutableListOf<Word>()
        val word = StringBuilder()
        var inQuotes = false
        var quoted = false
        var from = 0
        fun emit(end: Int) {
            if (word.isNotEmpty()) result.add(Word(raw.substring(from, end), word.toString(), quoted, inQuotes))
            from = end + 1
            quoted = false
            word.setLength(0)
        }
        var i = 0
        if (raw.startsWith('/')) {
            // A pasted absolute path may have several words before the next field.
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
                if (token in pending || token.startsWith('"') || token.startsWith('~') ||
                    token.substringBefore(':', "") in fields) {
                    i = space
                    break
                }
            }
            val path = raw.substring(0, i)
            result.add(Word(path, path, false))
            from = i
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
                        fold(word.dropLast(1).toString()) in fields) -> {
                    if (word.isEmpty()) quoted = true
                    inQuotes = true
                }
                c.isWhitespace() && !inQuotes && result.size < MAX_PARTS - 1 -> emit(i - 1)
                else -> word.append(c)
            }
        }
        emit(i)
        return result
    }
}
