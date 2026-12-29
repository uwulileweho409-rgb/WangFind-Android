package com.wangfind.android.index

import com.wangfind.android.model.Sort
import java.math.BigDecimal
import java.math.RoundingMode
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
        private val maxBytes = Long.MAX_VALUE.toBigDecimal()
        private val preciseReal = (1L shl 53).toBigDecimal()
        fun requestsPending(query: String): Boolean = '\u0000' !in query &&
            QueryGrammar.words(query).any { it.isPending }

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

            fun date(column: String, op: String, span: QueryGrammar.DateBounds) {
                val start = span.start.toString()
                val next = span.next.toString()
                when (op) {
                    ">" -> add("$column>=?", next)
                    ">=" -> add("$column>=?", start)
                    "<" -> add("$column<?", start)
                    "<=" -> add("$column<?", next)
                    else -> add("($column>=? AND $column<?)", start, next)
                }
            }

            fun size(op: String, bytes: BigDecimal) {
                if (bytes > maxBytes) {
                    add(if (op == "<" || op == "<=") "dir=0" else "0")
                    return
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
                        return
                    }
                }
                val condition = SizePredicate("size$op?", bound.toPlainString())
                sizePredicates.add(condition)
                add("(dir=0 AND ${condition.sql})", condition.value)
            }

            fun sourceClause(labels: List<String>) = if (labels.size == 1) "source=?"
                else "source IN (${marks(labels.size)})"
            fun addSources(labels: List<String>) {
                add(sourceClause(labels), *labels.toTypedArray())
                labels.forEach { hints.add(MatchTerm(MatchField.SOURCE, it)) }
            }

            for (term in QueryGrammar.terms(query, today, zone)) {
                val part = term.part
                val text = term.text
                if (text.isEmpty()) continue
                when (part.field) {
                    QueryField.STATUS -> pendingOnly = true
                    QueryField.EXT -> {
                        // Keep the single natural shorthand on its original equality plan.
                        if (term.labels.isEmpty()) {
                            add("(dir=0 AND ext=?)", text)
                            hints.add(MatchTerm(MatchField.EXTENSION, text))
                        } else {
                            add("(dir=0 AND ext IN (${marks(term.labels.size)}))", *term.labels.toTypedArray())
                            term.labels.forEach { hints.add(MatchTerm(MatchField.EXTENSION, it)) }
                        }
                    }
                    QueryField.TYPE -> when (text) {
                        "文件" -> add("dir=0")
                        "文件夹" -> add("dir=1")
                        else -> add("kind=?", text)
                    }
                    QueryField.SOURCE -> addSources(term.labels)
                    QueryField.SIZE -> size(term.op, checkNotNull(term.bytes))
                    QueryField.DATE -> date("event_time", term.op, checkNotNull(term.bounds))
                    QueryField.MODIFIED -> date("modified", term.op, checkNotNull(term.bounds))
                    QueryField.PATH -> path(part.value, text)
                    QueryField.NAME, QueryField.FUZZY, QueryField.KEYWORD -> {
                        if (term.labels.isNotEmpty()) {
                            // A bare app name may also match a file with that word.
                            add("(${sourceClause(term.labels)} OR instr(search_key,?)>0)",
                                *(term.labels + text).toTypedArray())
                            term.labels.forEach { hints.add(MatchTerm(MatchField.TEXT, text, alternateSource = it)) }
                            continue
                        }
                        val fuzzy = part.field == QueryField.FUZZY
                        hints.add(MatchTerm(MatchField.TEXT, text, fuzzy = fuzzy))
                        if (fuzzy) add(FUZZY, fuzzyPattern(text))
                        else add("instr(search_key,?)>0", text)
                        val grams = Grams.plan(text, fuzzy)
                        tokens.addAll(grams.terms)
                        numericGrams = numericGrams || grams.numericSelection
                    }
                }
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
