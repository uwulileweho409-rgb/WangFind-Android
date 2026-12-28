package com.wangfind.android.model

import org.junit.Assert.assertEquals
import org.junit.Test

class SearchCadenceTest {
    @Test fun firstEditRunsImmediatelyAndBurstWaitIsBoundedPerEdit() {
        val policy = SearchCadence()
        assertEquals(0L, policy.waitMillis("毕", 0))
        assertEquals(36L, policy.waitMillis("毕业", 0))
        assertEquals(36L, policy.waitMillis("毕业设", 89))
        assertEquals(0L, policy.waitMillis("毕业设计", 179))
        repeat(100) { assertEquals(36L, policy.waitMillis("bysj", 180L + it)) }
        assertEquals(0L, policy.waitMillis("ext:pdf", 390))
    }

    @Test fun clearReopenAndClockDiscontinuityResetTheWindow() {
        val policy = SearchCadence()
        assertEquals(0L, policy.waitMillis("资料", 111))
        assertEquals(0L, policy.waitMillis("", 118))
        assertEquals(0L, policy.waitMillis("文档", 119))
        assertEquals(0L, policy.waitMillis("文", 2))
        policy.reset()
        assertEquals(0L, policy.waitMillis("报告", 4))
        assertEquals(0L, policy.waitMillis(" ", 5))
        assertEquals(0L, policy.waitMillis("报告", 6))
    }

    @Test fun lengthLimitDoesNotSplitASupplementaryCjkCharacter() {
        val good = "字".repeat(1022) + "𠀀"
        assertEquals(good, good.boundedSearch())
        assertEquals(good, (good + "页").boundedSearch())
        val prefix = "文".repeat(1023)
        assertEquals(prefix, (prefix + "𠀀").boundedSearch())
        assertEquals(prefix + "件", (prefix + "件图").boundedSearch())
    }
}
