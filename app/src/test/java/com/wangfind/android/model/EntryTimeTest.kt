package com.wangfind.android.model

import org.junit.Assert.assertEquals
import org.junit.Test

class EntryTimeTest {
    private val old = Entry("/volume/old.pdf", "old.pdf", modified = 99L, seen = 500_000, baseline = true)

    @Test fun aLateMediaRegistrationDoesNotMakeAnOldFileNew() {
        val moved = old.copy(path = "/volume/archive/old.pdf", added = 820_000)
        assertEquals(99L, moved.eventTime)
        assertEquals(820_000L, moved.added)
    }

    @Test fun allowMediaTimestampsAtTheBoundaryAndBeforeTheBaseline() {
        assertEquals(560_000L, old.copy(added = 560_000).eventTime)
        assertEquals(99L, old.copy(added = 560_001).eventTime)
        assertEquals(400_000L, old.copy(added = 400_000).eventTime)
    }

    @Test fun aRealNewCopyPreservingOldModificationTimeUsesDiscovery() {
        assertEquals(500_000L, old.copy(baseline = false).eventTime)
        assertEquals(980_000L, old.copy(baseline = false, added = 980_000).eventTime)
        assertEquals(99L, old.eventTime)
    }
    @Test fun editingOrMovingHistoricalFilesKeepsTheOriginalReferenceTime() {
        val edited = old.copy(baselineTime = 99, modified = 620_000L)
        assertEquals(99L, edited.eventTime)
        assertEquals(99L, edited.copy(added = 910_000L).eventTime)
        assertEquals(500_000L, edited.copy(baseline = false).eventTime)
    }
}
