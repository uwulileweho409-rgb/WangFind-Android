package com.wangfind.android.ui

import com.wangfind.android.model.Entry
import com.wangfind.android.model.Page
import com.wangfind.android.model.Sort
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ListTimeTest {
    private val modified = Instant.parse("2020-01-02T12:00:00Z").toEpochMilli()
    private val added = Instant.parse("2021-01-02T12:00:00Z").toEpochMilli()
    private val seen = Instant.parse("2022-01-02T12:00:00Z").toEpochMilli()
    private val file = Entry("/synthetic/paper.pdf", "paper.pdf", modified = modified, added = added, seen = seen)
    private val pages = listOf(Page.HOME, Page.SEARCH)

    @Test fun missingHistoricalClocksStillIdentifyBaselineAndNeverSubstituteDiscovery() {
        for (page in pages) {
            val unknown = file.copy(added = 0, baseline = true, modified = 0)
            assertEquals("历史 · 时间未知", unknown.listTime(page, Sort.NEWEST))
            val edited = unknown.copy(modified = modified, baselineTime = 0, added = seen + 60_001)
            assertEquals("历史 · 时间未知", edited.listTime(page, Sort.NEWEST))
            assertEquals("修改 ${dateText(modified)}", edited.listTime(page, Sort.MODIFIED))
        }
    }

    @Test fun arrivalAndModificationStayDistinctForANewlyRegisteredOldPdf() {
        for (page in pages) {
            assertEquals(dateText(added), file.listTime(page, Sort.NEWEST))
            assertEquals("修改 ${dateText(modified)}", file.listTime(page, Sort.MODIFIED))
            for (sort in listOf(Sort.SIZE, Sort.NAME, Sort.TYPE)) {
                assertEquals(dateText(added), file.listTime(page, sort))
            }
        }
    }

    @Test fun firstSightAndModificationFallbacksDoNotClaimADownload() {
        val discovered = file.copy(added = 0)
        val undated = discovered.copy(seen = 0)
        for (page in pages) {
            assertEquals("发现 ${dateText(seen)}", discovered.listTime(page, Sort.NEWEST))
            assertEquals("修改 ${dateText(modified)}", undated.listTime(page, Sort.NEWEST))
            assertNull(undated.copy(modified = 0).listTime(page, Sort.NEWEST))
            assertNull(file.copy(modified = 0).listTime(page, Sort.MODIFIED))
        }
    }

    @Test fun lateRegistrationAndEditsCannotPromoteTheDateOfAHistoricalFile() {
        val history = file.copy(baseline = true, baselineTime = modified, modified = added, added = 0)
        for (page in pages) {
            val original = "历史 · ${dateText(modified)}"
            assertEquals(original, history.listTime(page, Sort.NEWEST))
            assertEquals(original, history.copy(added = seen + 60_001).listTime(page, Sort.NEWEST))
            assertEquals("历史 · ${dateText(seen + 60_000)}",
                history.copy(added = seen + 60_000).listTime(page, Sort.NEWEST))
            assertEquals("修改 ${dateText(added)}", history.listTime(page, Sort.MODIFIED))
        }
    }

    @Test fun trashAndOtherPagesKeepTheirExistingClocks() {
        for (sort in Sort.entries) {
            assertEquals("移入于 ${dateText(seen)}", file.listTime(Page.TRASH, sort))
            assertNull(file.copy(seen = 0).listTime(Page.TRASH, sort))
            for (page in listOf(Page.FILES, Page.RECENT, Page.FAVORITES, Page.DUPLICATES)) {
                assertEquals(dateText(modified), file.listTime(page, sort))
            }
        }
    }
}
