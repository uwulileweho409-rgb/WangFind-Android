package com.wangfind.android.index

import com.wangfind.android.model.Entry
import com.wangfind.android.model.MatchHints
import java.io.File
import java.util.Locale
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MatchProjectionContractTest {
    private val dictionary by lazy {
        val data = listOf(File("src/main/assets/pinyin.txt"), File("app/src/main/assets/pinyin.txt"))
            .first { it.isFile }
        Pinyin(data.bufferedReader())
    }

    private fun project(name: String, query: String): MatchHints =
        MatchProjector(SearchQuery.parse(query).hints, dictionary).hints(Entry("/x/$name", name))

    /** A deliberately literal per-position oracle, independent of interval merging. */
    private fun runs(mask: BooleanArray): List<IntRange> = buildList {
        var first = 0
        while (first < mask.size) {
            if (!mask[first]) {
                first++
                continue
            }
            var end = first + 1
            while (end < mask.size && mask[end]) end++
            add(first until end)
            first = end
        }
    }

    @Test fun asciiLiteralAndMetadataNeverRequestAReadingDictionary() {
        fun direct(name: String, query: String): MatchHints =
            MatchProjector(SearchQuery.parse(query).hints) { error("Unexpected dictionary load") }
                .hints(Entry("/课程/$name", name, source = "微信"))
        val random = Random(92841)
        val alphabet = "aaAbBA"
        repeat(200) {
            val name = String(CharArray(50) { alphabet[random.nextInt(alphabet.length)] })
            val lowered = name.lowercase(Locale.ROOT)
            val words = listOf("aba", "aaa", "baab", "unmatched")
            val selected = BooleanArray(name.length)
            for (word in words) for (i in lowered.indices) {
                if (lowered.startsWith(word, i)) selected.fill(true, i, i + word.length)
            }
            assertEquals(runs(selected), direct(name, words.joinToString(" ")).nameRanges)
        }
        assertEquals(listOf(0..3), direct("毕业设计.doc", "毕业 设计").nameRanges)
        assertEquals(MatchHints(listOf(3..5), reason = "来源"), direct("报告.zip", "微信 zip"))
        assertEquals(MatchHints(pathRanges = listOf(1..2), reason = "路径"), direct("文件", "path:课程"))
        assertEquals(listOf(0..0, 2..2), direct("a-a", "~aa").nameRanges)
        assertTrue(direct("a-a", "~aaz").nameRanges.isEmpty())
    }

    @Test fun pronunciationOffsetsKeepOnlyCharactersThatContributedToTheMatch() {
        val random = Random(1457)
        val punctuation = listOf("", " ", "-", "_", " · ", "📚", "—", "…", "（）")
        repeat(180) {
            val name = buildString {
                append("ﬃ_")
                for (c in "毕业设计") {
                    append(c)
                    append(punctuation[random.nextInt(punctuation.size)])
                }
                append("2026.pdf")
            }
            val wanted = runs(BooleanArray(name.length) { name[it] in "毕业设计" })
            val fuzzy = runs(BooleanArray(name.length) { name[it] in "毕计" })
            assertEquals(MatchHints(wanted, reason = "拼音"), project(name, "biyesheji"))
            assertEquals(MatchHints(wanted, reason = "拼音首字母"), project(name, "bysj"))
            assertEquals(MatchHints(fuzzy, reason = "模糊匹配"), project(name, "~毕计"))
        }
        val compound = "重庆-银行_重庆-银行.zip"
        assertEquals(listOf(0..1, 3..4, 6..7, 9..10), project(compound, "cqyh").nameRanges)
        assertEquals(listOf(0..1, 3..4, 6..7, 9..10), project(compound, "chongqingyinhang").nameRanges)
    }

    @Test fun longTracesAndCompatibilityCharactersRemainAlignedWithIndexedAliases() {
        val long = "毕业-设计_".repeat(300)
        val projected = project(long, "bysj")
        assertEquals(600, projected.nameRanges.size)
        assertEquals(0..1, projected.nameRanges.first())
        assertEquals((long.length - 3)..(long.length - 2), projected.nameRanges.last())
        for (name in listOf("ﬃ毕业-设计.doc", "重命名（重庆）", "𠀀报告A", "ＡＢＣ资料", long)) {
            val key = dictionary.key(name).split('\u001f')
            val trace = dictionary.project(fold(name))
            assertEquals(listOf(trace.full, trace.initials), key.drop(1))
            assertTrue(trace.fullOffsets.take(trace.full.length).all { it in key.first().indices })
            assertTrue(trace.initialOffsets.take(trace.initials.length).all { it in key.first().indices })
        }
    }
}
