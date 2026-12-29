package com.wangfind.android.ui

import org.junit.Assert.*
import org.junit.Test

class SizeQueryTest {
    @Test fun quickControlsUseTheSameLocalizedAndQuotedBoundsAsSql() {
        for (raw in listOf("报告 大小：>10兆", "报告 size:\">10 MB\"")) {
            val query = SizeQuery(raw)
            assertTrue(query.active)
            assertEquals("自定大小", activeSizeLabel(raw))
            assertEquals("报告 size:<1MB", query.apply(SizeChoice.SMALL))
        }
        val removed = SizeQuery("size:>10MB /Download 校园").apply(SizeChoice.ANY)
        assertEquals(listOf("/download", "校园"),
            com.wangfind.android.index.SearchQuery.parse(removed).values)
    }
    @Test fun activeLabelDistinguishesNamesFromQuotedTextAndPredicates() {
        for (query in listOf("", "bysj", "毕业 设计", "ext:pdf", "\"size:>100MB\"", "name:size:>100MB")) {
            assertNull(query, activeSizeLabel(query))
        }
        assertEquals(SizeChoice.HUGE.label, activeSizeLabel("毕业 size:>100MB"))
        assertEquals(SizeChoice.MEDIUM.label, activeSizeLabel(SizeChoice.MEDIUM.expression))
        assertEquals("自定大小", activeSizeLabel("大小:>9兆"))
    }

    @Test fun manualPredicatesAreReplacedButQuotedNamesAreUntouched() {
        val query = SizeQuery("ext:pdf \"二组 size:>20MB\" 大小:>=2兆 \".ppt\" size:<100M")
        assertTrue(query.active)
        assertNull(query.choice)
        assertEquals(
            "ext:pdf \"二组 size:>20MB\" \".ppt\" size:>100MB",
            query.apply(SizeChoice.HUGE),
        )
        assertEquals("ext:pdf \"二组 size:>20MB\" \".ppt\"", query.apply(SizeChoice.ANY))
    }

    @Test fun boundsCanBeSelectedOrRemovedAndDoNotApplyToNameLiterals() {
        val typed = "bysj name:size:>100MB \"size:<20GB\""
        val after = SizeQuery(typed).apply(SizeChoice.MEDIUM)
        assertEquals("$typed size:>=1MB size:<10MB", after)
        assertEquals(SizeChoice.MEDIUM, SizeQuery(after).choice)
        assertEquals(typed, SizeQuery(after).apply(SizeChoice.ANY))
        assertEquals(SizeChoice.ANY, SizeQuery(typed).choice)
        assertEquals("size:>100MB", SizeQuery("").apply(SizeChoice.HUGE))
    }

    @Test fun incompleteQuotesAndQueriesAtTheWordLimitStayUntouched() {
        for (raw in listOf("bysj \"unfinished", "abc ".repeat(23))) {
            val query = SizeQuery(raw)
            assertFalse(query.editable)
            assertEquals(raw, query.apply(SizeChoice.LARGE))
        }
    }
}
