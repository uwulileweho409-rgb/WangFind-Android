package com.wangfind.android.ui

import com.wangfind.android.model.Entry
import com.wangfind.android.model.MatchHints
import com.wangfind.android.model.Page
import com.wangfind.android.model.Sort
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ListMetadataTest {
    private val file = Entry(
        "/synthetic/毕业设计.pdf", "毕业设计.pdf", size = 1_363_148L,
        source = "微信", added = 1_611_446_400_000L,
    )

    @Test fun filenamePinyinDoesNotDecorateUnitOrClockText() {
        val label = file.listMetadata(Page.SEARCH, Sort.NEWEST, MatchHints(reason = "拼音"), false)
        assertTrue(label.value.contains("1.3 MB"))
        assertTrue(label.value.contains("拼音"))
        assertTrue(label.ranges.isEmpty())
    }

    @Test fun sourceOffsetsFollowSeparatorsAndIndependentMatchReasons() {
        val source = MatchHints(reason = "路径", sourceMatched = true)
        for (enlarged in listOf(true, false)) {
            val label = file.listMetadata(Page.SEARCH, Sort.NEWEST, source, enlarged)
            assertEquals("微信", label.value.substring(label.ranges.single()))
            assertEquals(!enlarged, label.value.contains("路径"))
            assertTrue(file.listMetadata(Page.HOME, Sort.NEWEST, source, enlarged).ranges.isEmpty())
        }
    }

    @Test fun unknownSourceMatchesTheValueOnlyAndDirectoriesHaveNoOriginBadge() {
        val match = MatchHints(reason = "来源")
        val label = file.copy(source = "未知").listMetadata(Page.SEARCH, Sort.NEWEST, match, false)
        assertEquals("未知", label.value.substring(label.ranges.single()))
        assertTrue(file.copy(dir = true).listMetadata(Page.SEARCH, Sort.NEWEST, match, false).ranges.isEmpty())
    }

    @Test fun directoryLabelsDescribeModificationEvenWhenSortedByArrival() {
        val entry = file.copy(modified = file.added - 8 * 86_400_000L)
        val changed = dateText(entry.modified)
        val arrival = dateText(entry.added)
        for (sort in Sort.entries) {
            val label = entry.listMetadata(Page.FILES, sort, null, false).value
            assertTrue(label.contains("修改 $changed"))
            assertTrue(!label.contains(arrival))
            assertEquals("修改 $changed", entry.copy(dir = true).listMetadata(Page.FILES, sort, null, false).value)
        }
        assertEquals("1.3 MB", file.listMetadata(Page.FILES, Sort.NEWEST, null, false).value)
        assertEquals("", file.copy(dir = true).listMetadata(Page.FILES, Sort.NEWEST, null, false).value)
        assertTrue(entry.listMetadata(Page.HOME, Sort.NEWEST, null, false).value.endsWith(arrival))
        assertTrue(entry.listMetadata(Page.SEARCH, Sort.MODIFIED, null, false).value.endsWith("修改 $changed"))
    }
}
