package com.wangfind.android.index

import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchQueryTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val today = LocalDate.of(2026, 6, 10)
    private val start = today.atStartOfDay(zone).toInstant().toEpochMilli()

    @Test fun commonExamplesAndCombinations() {
        val compound = SearchQuery.parse("今天 pdf", zone, today)
        assertEquals(listOf(start.toString(), (start + 86400000L).toString(), "pdf"), compound.values)
        assertTrue(compound.clauses.contains("(dir=0 AND ext=?)"))
        val wechat = SearchQuery.parse("微信 zip")
        assertEquals(listOf("微信", "zip"), wechat.values)
        assertEquals(listOf("source=?", "(dir=0 AND ext=?)"), wechat.clauses)
        assertEquals(listOf("pdf", "docx"), SearchQuery.parse("ext:PDF;.Docx").values)
        assertEquals(listOf("文档", "图片"), SearchQuery.parse("type:doc 类型:图片").values)
        assertEquals(listOf("qq"), SearchQuery.parse("name:QQ").values)
        assertEquals(listOf("QQ"), SearchQuery.parse("source:QQ").values)
        val plain = SearchQuery.parse("bysj 概率")
        assertEquals(listOf("bysj", "概率"), plain.values)
        assertTrue(plain.match.contains("\"by\""))
        assertTrue(plain.match.contains("\"概率\""))
    }

    @Test fun preciseSizeAndCalendarBoundaries() {
        val q = SearchQuery.parse("size:>100MB size:<=1.5GiB")
        assertEquals(listOf("(dir=0 AND size>?)", "(dir=0 AND size<=?)"), q.clauses)
        assertEquals(listOf("104857600", "1610612736.0"), q.values)
        assertEquals(listOf("0"), SearchQuery.parse("size:0").values)
        val invalid = "size:>9xe"
        assertEquals(listOf(invalid), SearchQuery.parse(invalid).values)
        val spring = SearchQuery.parse("dm:2026-03-08", ZoneId.of("America/New_York"), today)
        assertEquals(23L * 3600000L, spring.values[1].toLong() - spring.values[0].toLong())
        assertTrue(spring.clauses.single().contains("modified"))
        val previous = SearchQuery.parse("昨天", zone, today)
        assertEquals(start.toString(), previous.values.last())
        val badDay = "date:2025-02-29"
        assertEquals(listOf(badDay), SearchQuery.parse(badDay).values)
    }

    @Test fun literalsAreParametersAndFuzzyEscapesWildcards() {
        val raw = """path:"/My Files/A_B%" "今天" 你好' OR 1=1 --"""
        val parsed = SearchQuery.parse(raw)
        assertEquals("/my files/a_b%", parsed.values.first())
        assertTrue(parsed.values.contains("今天"))
        assertFalse(parsed.clauses.any { it.contains("1=1") || it.contains("你好") || it.contains("--") })
        assertFalse(parsed.match.contains("'"))
        assertEquals(listOf("%a%!_%!%%!!%b%"), SearchQuery.parse("~a_%!b").values)
        assertTrue(SearchQuery.parse("~a_%!b").match.contains("\"a\""))
        assertTrue(SearchQuery.parse("%_").match.isEmpty())
        assertEquals(listOf("毕业 设"), SearchQuery.parse("\"毕业 设").values)
    }

    @Test fun pathSpellingKeepsFullWidthChars() {
        val pasted = "/资料/论文（终稿）０３.pdf"
        assertEquals(listOf("/资料/论文(终稿)03.pdf", pasted), SearchQuery.parse(pasted).values)
        assertEquals(listOf("论文(终稿)", "论文（终稿）"), SearchQuery.parse("path:论文（终稿）").values)
        assertEquals(listOf("论文(终稿)", "论文（终稿）"), SearchQuery.parse("路径：论文（终稿）").values)
    }

    @Test fun longInputHasBoundedSqlParametersAndNoFtsOperators() {
        val r = SearchQuery.parse("ext:" + (0..500).joinToString(",") + " \"NEAR OR AND\" " + "a ".repeat(300))
        assertTrue(r.values.size <= 24 * 32)
        assertFalse(r.match.contains(" OR "))
        assertFalse(r.match.contains(" NEAR "))
        assertTrue(r.match.split(' ').size <= 16)
    }
}
