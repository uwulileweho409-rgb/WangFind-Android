package com.wangfind.android.index

import java.io.Reader
import java.text.Normalizer
import java.util.Locale

/** Searchable text stays separate from the real path and is never used for file operations. */
internal fun fold(text: String): String =
    Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT)

/**
 * kMandarin, packed by syllable. A two-level lookup avoids boxed Int keys and allocates
 * only the populated Unicode pages. Each syllable string is shared by many characters.
 */
internal class Pinyin(reader: Reader) {
    private val pages = arrayOfNulls<Array<String?>>(0x1100)

    init {
        reader.buffered().useLines { rows ->
            rows.forEach { row ->
                val split = row.indexOf(' ')
                check(split in 1..8)
                val syllable = row.substring(0, split)
                var i = split + 1
                while (i < row.length) {
                    val cp = row.codePointAt(i)
                    val page = cp ushr 8
                    val table = pages[page] ?: arrayOfNulls<String>(256).also { pages[page] = it }
                    table[cp and 255] = syllable
                    i += Character.charCount(cp)
                }
            }
        }
    }

    private fun reading(codePoint: Int): String? = pages[codePoint ushr 8]?.get(codePoint and 255)

    /** Optional UTF-16 projection used only for visible result highlighting. */
    class Trace(length: Int = 16) {
        var fullOffsets = IntArray(length.coerceIn(8, 1024) * 2)
            private set
        var initialOffsets = IntArray(length.coerceIn(8, 1024))
            private set
        private var count = 0
        private var initialsCount = 0
        var full = ""
        var initials = ""

        fun append(position: Int, letters: Int, initialLetters: Int = 1) {
            if (count + letters > fullOffsets.size) {
                fullOffsets = fullOffsets.copyOf(maxOf(count + letters, fullOffsets.size * 2))
            }
            if (initialsCount + initialLetters > initialOffsets.size) {
                initialOffsets = initialOffsets.copyOf(maxOf(initialsCount + initialLetters, initialOffsets.size * 2))
            }
            repeat(letters) { fullOffsets[count++] = position }
            repeat(initialLetters) { initialOffsets[initialsCount++] = position }
        }
    }

    fun key(name: String, trace: Trace? = null): String = build(fold(name), trace, true)

    /** DisplayText already normalized this name. Avoid a second fold and a discarded index key. */
    fun project(normalized: String): Trace = Trace(normalized.length).also { build(normalized, it, false) }

    private fun build(literal: String, trace: Trace?, needKey: Boolean): String {
        val firstHan = literal.indexOfFirst { it.code > 127 }
        if (firstHan < 0) return literal
        val full = StringBuilder()
        val initials = StringBuilder()
        var used = false
        var i = 0
        while (i < literal.length) {
            val cp = literal.codePointAt(i)
            val reading = reading(cp)
            if (reading != null) {
                used = true
                val phrase = phrases[literal[i]]?.firstOrNull { literal.startsWith(it.text, i) }
                if (phrase == null) {
                    full.append(reading)
                    initials.append(reading.first())
                    trace?.append(i, reading.length)
                } else {
                    full.append(phrase.full)
                    initials.append(phrase.initials)
                    if (trace != null) {
                        var at = i
                        for (word in phrase.words) {
                            trace.append(at, word.length)
                            at += Character.charCount(literal.codePointAt(at))
                        }
                    }
                    i += phrase.text.length
                    continue
                }
            } else if (Character.isLetterOrDigit(cp)) {
                full.appendCodePoint(cp)
                initials.appendCodePoint(cp)
                trace?.append(i, Character.charCount(cp), Character.charCount(cp))
            }
            i += Character.charCount(cp)
        }
        if (!used) return literal
        if (trace != null) {
            trace.full = full.toString()
            trace.initials = initials.toString()
        }
        if (!needKey) return literal
        // Keep separators so a substring cannot straddle the original and an alias.
        return "$literal\u001f$full\u001f$initials"
    }

    private class Phrase(val text: String, pinyin: String) {
        val full = pinyin.replace(" ", "")
        val words = pinyin.split(' ')
        val initials = words.joinToString("") { it.take(1) }
    }

    companion object {
        // Small deterministic exceptions to the mainland default, longest match first.
        // A pronunciation is chosen per phrase. There is no exponential variant expansion.
        private val phrases = listOf(
            Phrase("重庆", "chong qing"), Phrase("重复", "chong fu"),
            Phrase("重新", "chong xin"), Phrase("重建", "chong jian"),
            Phrase("重命名", "chong ming ming"), Phrase("重启", "chong qi"),
            Phrase("重置", "chong zhi"), Phrase("重试", "chong shi"),
            Phrase("重播", "chong bo"), Phrase("重做", "chong zuo"),
            Phrase("长安", "chang an"), Phrase("长城", "chang cheng"),
            Phrase("长江", "chang jiang"), Phrase("长度", "chang du"),
            Phrase("长期", "chang qi"), Phrase("长春", "chang chun"),
            Phrase("长沙", "chang sha"), Phrase("长征", "chang zheng"),
            Phrase("长达", "chang da"), Phrase("长图", "chang tu"),
            Phrase("长途", "chang tu"), Phrase("长久", "chang jiu"),
            Phrase("长三角", "chang san jiao"), Phrase("特长", "te chang"),
            Phrase("银行", "yin hang"), Phrase("行业", "hang ye"),
            Phrase("行长", "hang zhang"), Phrase("行情", "hang qing"),
            Phrase("行号", "hang hao"), Phrase("排行", "pai hang"),
            Phrase("同行业", "tong hang ye"), Phrase("一行", "yi hang"),
            Phrase("音乐", "yin yue"), Phrase("乐器", "yue qi"),
            Phrase("乐曲", "yue qu"), Phrase("乐谱", "yue pu"),
            Phrase("乐队", "yue dui"), Phrase("乐章", "yue zhang"),
            Phrase("声乐", "sheng yue"), Phrase("还款", "huan kuan"),
            Phrase("归还", "gui huan"), Phrase("偿还", "chang huan"),
            Phrase("还原", "huan yuan"), Phrase("调研", "diao yan"),
            Phrase("调查", "diao cha"), Phrase("调用", "diao yong"),
            Phrase("调度", "diao du"), Phrase("调试", "tiao shi"),
            Phrase("调整", "tiao zheng"), Phrase("调节", "tiao jie"),
            Phrase("角色", "jue se"), Phrase("角度", "jiao du"),
            Phrase("会计", "kuai ji"), Phrase("厦门", "xia men"),
            Phrase("朝阳", "chao yang"), Phrase("朝鲜", "chao xian"),
            Phrase("单于", "chan yu"), Phrase("单县", "shan xian"),
            Phrase("便宜", "pian yi"), Phrase("处理", "chu li"),
            Phrase("校对", "jiao dui"), Phrase("校验", "jiao yan"),
            Phrase("下载", "xia zai"), Phrase("薄荷", "bo he"),
            Phrase("给予", "ji yu"), Phrase("供给", "gong ji"),
            Phrase("着陆", "zhuo lu"), Phrase("了解", "liao jie"),
            Phrase("地理", "di li"), Phrase("地图", "di tu"),
            Phrase("传记", "zhuan ji"), Phrase("传输", "chuan shu"),
            Phrase("传递", "chuan di"), Phrase("弹琴", "tan qin"),
            Phrase("弹奏", "tan zou"), Phrase("弹性", "tan xing"),
            Phrase("发现", "fa xian"), Phrase("乾燥", "gan zao"),
            Phrase("解决", "jie jue"), Phrase("差异", "cha yi"),
            Phrase("出差", "chu chai"), Phrase("差旅", "chai lv"),
            Phrase("参与", "can yu"), Phrase("人参", "ren shen"),
            Phrase("参差", "cen ci"), Phrase("佛山", "fo shan"),
            Phrase("大厦", "da sha"), Phrase("藏族", "zang zu"),
            Phrase("西藏", "xi zang"), Phrase("宝藏", "bao zang"),
            Phrase("收藏", "shou cang"), Phrase("下载量", "xia zai liang")
        ).sortedByDescending { it.text.length }.groupBy { it.text.first() }
    }
}

/**
 * The FTS simple tokenizer receives only space-separated letters and digits.
 * All unigrams are indexed for single Han characters and optional fuzzy searches.
 * Bigrams cover arbitrary substrings, including the middle of a Latin word.
 * FTS supplies candidates only. The complete literal is always checked in SQL.
 */
internal object Grams {
    private inline fun walk(
        text: String,
        emit: (Long) -> Unit
    ) {
        var previous = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            if (!Character.isLetterOrDigit(cp)) {
                previous = 0
                continue
            }
            emit(cp.toLong())
            if (previous != 0) emit((previous.toLong() shl 21) or cp.toLong())
            previous = cp
        }
    }

    private fun StringBuilder.token(pair: Long) {
        if (pair > 0x10ffffL) appendCodePoint((pair ushr 21).toInt())
        appendCodePoint((pair and 0x1fffffL).toInt())
    }

    fun index(key: String): String = buildString(key.length * 3) {
        val seen = HashSet<Long>(key.length.coerceAtMost(1024) * 2)
        walk(key) { pair ->
            if (seen.add(pair)) {
                if (isNotEmpty()) append(' ')
                token(pair)
            }
        }
    }

    data class QueryPlan(val terms: List<String>, val numericSelection: Boolean)

    fun query(key: String, fuzzy: Boolean): List<String> = plan(key, fuzzy).terms

    fun plan(key: String, fuzzy: Boolean): QueryPlan {
        val singles = linkedSetOf<Long>()
        val pairs = linkedSetOf<Long>()
        walk(key) { if (it > 0x10ffffL) pairs.add(it) else singles.add(it) }
        val candidates = if (fuzzy || pairs.isEmpty()) singles else pairs
        // Long filenames often share a broad prefix but end in a numeric serial,
        // date or version. Taking only the first eight may intersect huge posting
        // lists before the exact SQL predicate can reject that common prefix.
        // Keep up to four digit-pairs from later in a non-fuzzy literal. Every
        // selected gram is still necessary for the exact substring; this is only
        // an FTS candidate-selection change. Fuzzy and nonnumeric queries retain
        // the previous token policy, with no schema change.
        val serial = if (!fuzzy && pairs.size > 8) pairs.filter {
            (it ushr 21).toInt() in '0'.code..'9'.code && (it and 0x1fffffL).toInt() in '0'.code..'9'.code
        }.takeLast(4).toSet() else emptySet()
        val selected = if (serial.isEmpty()) candidates.take(8)
            else pairs.filterNot { it in serial }.take(8 - serial.size) + serial
        // Keep FTS expression depth bounded even for pasted long names.
        return QueryPlan(selected.map { buildString { append('"'); token(it); append('"') } }, serial.isNotEmpty())
    }
}
