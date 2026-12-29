package com.wangfind.android.ui

import com.wangfind.android.model.Entry
import com.wangfind.android.model.Filter
import com.wangfind.android.model.Page
import com.wangfind.android.model.Sort
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

class DisplayRulesTest {
    private val china = ZoneId.of("Asia/Shanghai")
    private val now = Instant.parse("2026-03-01T16:01:00Z")

    @Test fun savedOrderIsDistinctFromFileArrivalTimeInBothSortControls() {
        assertEquals("收藏顺序", Sort.NEWEST.titleFor(Page.FAVORITES))
        assertEquals("新增时间", Sort.NEWEST.titleFor(Page.HOME))
        // Native Files sorts by actual mtime. Its default and explicit
        // modification-time choices must resolve to one entry and one label.
        assertEquals("修改时间", Sort.NEWEST.titleFor(Page.FILES))
        assertEquals("修改时间", Sort.MODIFIED.titleFor(Page.FILES))
        assertEquals(Sort.MODIFIED, Sort.NEWEST.displayOrderFor(Page.FILES))
        val options = Sort.entries.filter { it.displayOrderFor(Page.FILES) == it }
        assertEquals(setOf(Sort.NAME, Sort.SIZE, Sort.TYPE, Sort.MODIFIED), options.toSet())
        for (page in listOf(Page.FAVORITES, Page.SEARCH, Page.HOME)) {
            assertEquals(Sort.entries, Sort.entries.map { it.displayOrderFor(page) })
        }
        assertEquals("新增时间", Sort.NEWEST.titleFor(Page.SEARCH))
        assertEquals("大小", Sort.SIZE.titleFor(Page.FAVORITES))
    }

    @Test fun todayStartsAtLocalMidnightAndMaintainsOtherPredicates() {
        val result = Filter(kind = "文档", source = "微信").period("今天", now, china)
        assertEquals(Instant.parse("2026-03-01T16:00:00Z").toEpochMilli(), result.from)
        assertEquals(Instant.parse("2026-03-02T16:00:00Z").toEpochMilli(), result.until)
        assertEquals("文档", result.kind)
        assertEquals("微信", result.source)
        val yesterday = result.period("昨天", now, china)
        assertEquals(result.from, yesterday.until)
        assertEquals(7L, ChronoUnit.DAYS.between(
            Instant.ofEpochMilli(result.period("最近七天", now, china).from),
            Instant.ofEpochMilli(result.until),
        ))
        assertEquals(30L, ChronoUnit.DAYS.between(
            Instant.ofEpochMilli(result.period("最近三十天", now, china).from),
            Instant.ofEpochMilli(result.until),
        ))
    }

    @Test fun threeLocalDaysIncludesTodayAndWorksAcrossMonthAndLeapBoundaries() {
        val time = Instant.parse("2024-03-01T05:00:00Z")
        val range = Filter(kind = "压缩包").period("最近三天", time, china)
        assertEquals("压缩包", range.kind)
        assertTrue(range.label in dateOptions)
        assertEquals(Instant.parse("2024-02-27T16:00:00Z").toEpochMilli(), range.from)
        assertEquals(Instant.parse("2024-03-01T16:00:00Z").toEpochMilli(), range.until)
    }

    @Test fun calendarRangeIncludesSelectedDateWithoutAssuming24Hours() {
        val shortDay = LocalDate.of(2026, 3, 8)
        val range = Filter().calendarRange(shortDay, shortDay, zone = ZoneId.of("America/New_York"))
        assertEquals(23 * 3600000L, range.until - range.from)
        assertTrue(runCatching { Filter().calendarRange(shortDay, shortDay.minusDays(1)) }.isFailure)
    }

    @Test fun recentWindowIncludesCurrentMillisecondAndCanBeReset() {
        val range = Filter().period("刚刚", now, china)
        assertEquals(now.toEpochMilli() - 600000L, range.from)
        assertEquals(now.toEpochMilli() + 1, range.until)
        assertEquals(Filter(), range.period("", now, china))
    }

    @Test fun filenameChecksRejectTraversalAndMisleadingBidiButKeepChineseAndEmoji() {
        listOf("", " ", "a ", ".", "..", "../bad", "d\\a", ".WangFind-trash", ".wangfind-WORK-1", "a\u0000b", "text\u202Eexe", "新".repeat(86))
            .forEach { assertNotNull(it, nameError(it)) }
        listOf(".nomedia", "毕业设计 3 (final).pdf", "新".repeat(85), "👩‍💻.txt", "A + B [01].zip")
            .forEach { assertNull(it, nameError(it)) }
        assertEquals("test⟨U+202E⟩exe", displayText("test\u202Eexe"))
        assertEquals("a⟨U+000A⟩b", displayText("a\nb"))
        assertEquals(".profile", baseName(".profile"))
        assertEquals("报告.v2", baseName("报告.v2.docx"))
    }

    @Test fun pathCrumbsKeepVolumeBoundariesAndDoNotInventUriPaths() {
        val trail = pathTrail(
            "/storage/ab/微信/中 文", mapOf("/storage/a" to "不可误选", "/storage/ab" to "存储卡"),
        )
        assertEquals(listOf("/storage/ab", "/storage/ab/微信", "/storage/ab/微信/中 文"), trail.map { it.first })
        assertEquals("存储卡", trail.first().second)
        val uri = "content://example.com/document/primary%3Afile.txt"
        assertEquals(listOf(uri to uri), pathTrail(uri, emptyMap()))
    }

    @Test fun selectionUsesPathsAndPickingExcludesDirectoriesAndPendingDownloads() {
        val one = Entry("/a/同名", "同名")
        val two = Entry("/b/同名", "同名")
        val items = listOf(one, two, Entry("/d", "d", dir = true), Entry("/p", "p", pending = true))
        assertEquals(4, eligiblePaths(items, false).size)
        assertEquals(setOf(one.path, two.path), eligiblePaths(items, true))
        assertEquals(setOf(two.path), toggleSelection(setOf(one.path), two.path, false))
        assertEquals(setOf(one.path, two.path), toggleSelection(setOf(one.path), two.path, true))
        assertTrue(toggleSelection(setOf(one.path), one.path, true).isEmpty())
    }

    @Test fun actionableSelectionsExcludeIncompleteDownloadsInAllModes() {
        val rows = listOf(
            Entry("/a/abc.pdf", "abc.pdf"),
            Entry("/a/folder", "folder", dir = true),
            Entry("/a/download.tmp", "download.tmp", pending = true),
        )
        assertEquals(setOf("/a/abc.pdf", "/a/folder"), actionablePaths(rows, false))
        assertEquals(setOf("/a/abc.pdf"), actionablePaths(rows, true))
    }

    @Test fun byteLabelsAndSearchTermsRespectBoundaries() {
        assertEquals("0 B", bytes(0L))
        assertEquals("1.5 KB", bytes(1536L))
        assertEquals("100 MB", bytes(100L * 1024 * 1024))
        assertEquals("8 EB", bytes(Long.MAX_VALUE))
        assertEquals("未知大小", bytes(-1L))
        assertEquals(listOf("概率", "PDF", "毕业 设计"), visibleTerms("今天 概率 ext:PDF \"毕业 设计\" size:>100MB"))
    }
}
