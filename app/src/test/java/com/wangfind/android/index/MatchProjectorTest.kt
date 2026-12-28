package com.wangfind.android.index

import com.wangfind.android.model.Entry
import com.wangfind.android.model.MatchHints
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MatchProjectorTest {
    private val dictionary by lazy {
        val data = listOf(File("src/main/assets/pinyin.txt"), File("app/src/main/assets/pinyin.txt"))
            .first { it.isFile }
        Pinyin(data.bufferedReader())
    }

    private fun run(name: String, query: String, source: String = "未知"): MatchHints {
        val terms = SearchQuery.parse(query).hints
        return MatchProjector(terms, dictionary).hints(
            Entry("/资料/课程/$name", name, source = source)
        )
    }

    @Test fun selectsTheOriginalHanCharactersNotLatinPositions() {
        val name = "📚毕业设计.pdf"
        assertEquals(MatchHints(listOf(2..5), emptyList(), "拼音首字母"), run(name, "bysj"))
        assertEquals(MatchHints(listOf(2..3), emptyList(), "拼音"), run(name, "biye"))
        assertEquals(MatchHints(listOf(4..5), emptyList(), "拼音"), run(name, "sheji"))
        assertEquals(listOf(2..2, 5..5), run(name, "~毕计").nameRanges)
        assertEquals(listOf(2..3, 7..9), run(name, "毕业 ext:pdf").nameRanges)
        assertEquals(listOf(0..1, 3..4), run("重庆-银行.zip", "cqyh").nameRanges)
        assertEquals("拼音", run("重庆银行.zip", "chongqingyinhang").reason)
    }

    @Test fun expandsOnlyMatchingVisibleGraphemesAndMergesOverlap() {
        assertEquals(listOf(1..1), run("xﬃ.doc", "ffi").nameRanges)
        assertEquals(listOf(0..1), run("e\u0301.pdf", "é").nameRanges)
        assertEquals(listOf(0..1), run("𠀀文.pdf", "𠀀").nameRanges)
        assertEquals(listOf(0..4), run("ＡｂｃＤｅ", "abc cde").nameRanges)
        assertEquals(listOf(0..1, 3..4), run("资料-资料.txt", "资料").nameRanges)
        assertTrue(run("毕业设计.pdf", "~计b").nameRanges.isEmpty())
    }

    @Test fun mixedFieldsRetainTheReasonAndTheSeparateSourceMatch() {
        val both = run("毕业设计.pdf", "bysj source:微信", "微信")
        assertEquals("拼音首字母", both.reason)
        assertEquals(listOf(0..3), both.nameRanges)
        assertTrue(both.sourceMatched)
        assertTrue(!run("毕业设计.pdf", "bysj", "微信").sourceMatched)
        assertTrue(!run("微信整理.zip", "name:微信", "微信").sourceMatched)
        assertTrue(!run("chatgpt.zip", "source:微信", "ChatGPT").sourceMatched)
    }

    @Test fun metadataDoesNotHighlightUnrelatedText() {
        val name = "报告.zip"
        assertEquals(MatchHints(emptyList(), listOf(4..5), "路径"), run(name, "path:课程"))
        assertEquals(MatchHints(listOf(3..5), emptyList(), "来源"), run(name, "微信 zip", "微信"))
        assertEquals(MatchHints(emptyList(), emptyList(), "来源"), run(name, "微信", "微信"))
        assertEquals(MatchHints(), run(name, "type:archive size:>10MB 今天"))
        assertEquals(MatchHints(), run(name, "ext:pdf"))
    }
}
