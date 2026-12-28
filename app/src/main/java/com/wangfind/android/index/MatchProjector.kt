package com.wangfind.android.index

import com.wangfind.android.model.Entry
import com.wangfind.android.model.MatchHints
import java.text.BreakIterator
import java.util.Locale

/**
 * Convert positions in normalized text, full pinyin or initials to original UTF-16
 * ranges. A literal match needs neither the reading dictionary nor per-letter objects.
 */
internal class MatchProjector(
    private val terms: List<MatchTerm>,
    private val dictionary: () -> Pinyin
) {
    constructor(terms: List<MatchTerm>, dictionary: Pinyin) : this(terms, { dictionary })

    fun hints(entry: Entry): MatchHints {
        var name: DisplayText? = null
        var path: DisplayText? = null
        var reading: Pinyin.Trace? = null
        val titles = ArrayList<IntRange>(1)
        val paths = ArrayList<IntRange>()
        var reason = ""
        var sourceMatched = false

        for (term in terms) {
            when (term.field) {
                MatchField.EXTENSION -> {
                    val dot = entry.name.lastIndexOf('.')
                    if (dot > 0 && fold(entry.name.substring(dot + 1)) == term.value) {
                        titles.add((dot + 1) until entry.name.length)
                    }
                }
                MatchField.SOURCE -> if (entry.source == term.value) {
                    sourceMatched = true
                    if (reason.isEmpty()) reason = "来源"
                }
                MatchField.PATH -> {
                    val display = path ?: DisplayText(entry.path).also { path = it }
                    if (display.match(term, paths) && reason.isEmpty()) reason = "路径"
                }
                MatchField.TEXT -> {
                    val display = name ?: DisplayText(entry.name).also { name = it }
                    if (display.match(term, titles)) {
                        if (term.fuzzy && reason.isEmpty()) reason = "模糊匹配"
                        continue
                    }
                    if (term.alternateSource == entry.source) {
                        sourceMatched = true
                        if (reason.isEmpty()) reason = "来源"
                        continue
                    }
                    if (!display.mayHaveReading) continue
                    val alias = reading ?: dictionary().project(display.text).also { reading = it }
                    if (display.match(term, titles, alias.full, alias.fullOffsets)) {
                        if (reason.isEmpty()) reason = if (term.fuzzy) "模糊匹配" else "拼音"
                        continue
                    }
                    if (display.match(term, titles, alias.initials, alias.initialOffsets) && reason.isEmpty()) {
                        reason = if (term.fuzzy) "模糊匹配" else "拼音首字母"
                    }
                }
            }
        }
        return MatchHints(merge(titles), merge(paths), reason, sourceMatched)
    }

    private fun merge(pieces: MutableList<IntRange>): List<IntRange> {
        if (pieces.size <= 1) return pieces
        pieces.sortBy { it.first }
        val merged = ArrayList<IntRange>()
        var current = pieces.first()
        for (i in 1 until pieces.size) {
            val next = pieces[i]
            if (next.first <= current.last + 1) {
                current = current.first..maxOf(current.last, next.last)
            } else {
                merged.add(current)
                current = next
            }
        }
        merged.add(current)
        return merged
    }

    private class DisplayText(private val original: String) {
        val text: String
        val mayHaveReading: Boolean
        private val simple: Boolean
        private var clusters: List<IntRange>? = null

        init {
            // ASCII and unified BMP Han are invariant under NFKC. Compatibility
            // ideographs, marks, emoji and other scripts take the full Unicode path.
            var basic = true
            var uppercase = false
            var nonAscii = false
            for (c in original) {
                if (c in 'A'..'Z') uppercase = true
                if (c.code > 127) {
                    nonAscii = true
                    if (c !in '\u3400'..'\u4dbf' && c !in '\u4e00'..'\u9fff') {
                        basic = false
                        break
                    }
                }
            }
            text = when {
                !basic -> fold(original)
                uppercase -> original.lowercase(Locale.ROOT)
                else -> original
            }
            mayHaveReading = nonAscii
            simple = basic || (text.length == original.length && original.none {
                Character.isSurrogate(it) || Character.getType(it) == Character.NON_SPACING_MARK.toInt() ||
                    it == '\u200d'
            })
        }

        fun match(
            term: MatchTerm, out: MutableList<IntRange>, target: String = text, alias: IntArray? = null
        ): Boolean {
            val needle = term.value
            if (needle.isEmpty() || target.length < needle.length) return false
            if (term.fuzzy) {
                // Defer publication until the whole subsequence matched. A failed
                // literal attempt can still be followed by a successful pinyin hit.
                val found = IntArray(needle.length)
                var count = 0
                var i = 0
                var from = 0
                while (i < needle.length) {
                    val width = Character.charCount(needle.codePointAt(i))
                    val hit = if (width == 1) target.indexOf(needle[i], from)
                        else target.indexOf(needle.substring(i, i + width), from)
                    if (hit < 0) return false
                    found[count++] = hit
                    from = hit + width
                    i += width
                }
                for (n in 0 until count) emit(found[n], found[n] + 1, out, alias)
                return true
            }

            var first = target.indexOf(needle)
            if (first < 0) return false
            var end = first + needle.length
            var from = first + 1
            while (from <= target.length - needle.length) {
                val next = target.indexOf(needle, from)
                if (next < 0) break
                if (next > end) {
                    emit(first, end, out, alias)
                    first = next
                }
                end = next + needle.length
                from = next + 1
            }
            emit(first, end, out, alias)
            return true
        }

        private fun emit(start: Int, end: Int, out: MutableList<IntRange>, alias: IntArray?) {
            if (alias == null) {
                display(start, end, out)
                return
            }
            // Several letters may represent one Han character. A gap represents
            // punctuation removed from the alias and must stay unhighlighted.
            var first = alias[start]
            var last = first
            for (i in start + 1 until end) {
                val at = alias[i]
                if (at > last + 1) {
                    display(first, last + 1, out)
                    first = at
                }
                last = at
            }
            display(first, last + 1, out)
        }

        private fun display(start: Int, end: Int, out: MutableList<IntRange>) {
            if (simple) {
                out.add(start until end)
                return
            }
            val map = clusters ?: mapClusters().also { clusters = it }
            if (map.isNotEmpty()) out.add(map[start].first..map[end - 1].last)
        }

        private fun mapClusters(): List<IntRange> {
            val positions = ArrayList<IntRange>(text.length)
            val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
            iterator.setText(original)
            var start = iterator.first()
            var end = iterator.next()
            while (end != BreakIterator.DONE) {
                val cluster = start until end
                repeat(fold(original.substring(start, end)).length) { positions.add(cluster) }
                start = end
                end = iterator.next()
            }
            // Do not guess if context-sensitive normalization changed boundary lengths.
            return if (positions.size == text.length) positions else emptyList()
        }
    }
}
