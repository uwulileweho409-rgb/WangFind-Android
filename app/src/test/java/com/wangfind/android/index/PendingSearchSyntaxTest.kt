package com.wangfind.android.index

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingSearchSyntaxTest {
    @Test fun onlyExplicitStandaloneFiltersRequestWaitingRows() {
        for (query in listOf("is:pending", " IS:PENDING  ", "状态：待确认", "ＩＳ：ｐｅｎｄｉｎｇ",
            "ext:pdf is:pending", "is:pending is:pending", "/根/课程 资料 is:pending ext:pdf",
            "path:\"课程 资料\" 状态:待确认", "\"is:pending\" is:pending")) {
            assertTrue(query, isPendingQuery(query))
            assertTrue(query, SearchQuery.parse(query).pendingOnly)
        }
        for (query in listOf("pending", "待确认", "is:", "is:pendingx", "x-is:pending", "~is:pending",
            "\"is:pending\"", "\"is:pending", "name:is:pending", "name:\"is:pending\"",
            "path:is:pending", "/根/课程/is:pending", "path:\"课程 is:pending\"",
            "\"/根/课程 is:pending 文件夹\"", "名称:状态:待确认", "is:ready")) {
            assertFalse(query, isPendingQuery(query))
            assertFalse(query, SearchQuery.parse(query).pendingOnly)
        }
        assertFalse(isPendingQuery("is:pending \u0000"))
    }

    @Test fun stateIsAnIndependentFilterNotAnFtsTermOrHighlight() {
        val plain = SearchQuery.parse("bysj ext:pdf source:微信 size:>100MB")
        val pending = SearchQuery.parse("is:pending bysj ext:pdf source:微信 size:>100MB")
        assertEquals(plain.copy(pendingOnly = true), pending)
        val status = SearchQuery.parse("状态：待确认")
        assertTrue(status.match.isEmpty() && status.values.isEmpty() && status.hints.isEmpty())
        assertEquals(listOf("is:pending"), SearchQuery.parse("\"is:pending\"").values)
    }
}
