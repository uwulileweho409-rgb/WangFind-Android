package com.wangfind.android.ui

import com.wangfind.android.model.Entry
import com.wangfind.android.model.MatchHints
import com.wangfind.android.model.Page
import org.junit.Assert.*
import org.junit.Test

class LocationLabelsTest {
    private val name = "毕业设计.pdf"
    private val roots = mapOf("/main" to "内部存储", "/card" to "存储卡")
    private fun doc(root: String, directory: String) =
        Entry("$root/$directory/$name", name, root = root, ext = "pdf")

    @Test fun distinguishTheFirstDifferentComponentAndKeepSharedTrailingNames() {
        val a = doc("/main", "课程/上学期/附件")
        val b = doc("/main", "课程/下学期/附件")
        val labels = distinctLocations(Page.HOME, listOf(a, b), roots)
        assertEquals("上学期/附件", a.parentLabel(null, labels[a.path]).value)
        assertEquals("下学期/附件", b.parentLabel(null, labels[b.path]).value)
        val mark = MatchHints(pathRanges = listOf(6..7))
        val matched = a.parentLabel(mark, labels[a.path])
        assertEquals("/main/课程/上学期/附件", matched.value)
        assertEquals("课程", matched.value.substring(matched.ranges.single()))
    }

    @Test fun differentVolumesKeepDistinctNamesAndRealSearchOffsetsAfterEscaping() {
        val a = doc("/main", "Download")
        val b = doc("/card", "Download")
        val labels = distinctLocations(Page.SEARCH, listOf(a, b), roots + ("/card" to "存\u202E储卡"))
        assertEquals("内部存储 / Download", a.parentLabel(null, labels[a.path]).value)
        val hints = MatchHints(pathRanges = listOf(6..9))
        val label = b.parentLabel(hints, labels[b.path])
        assertEquals("存⟨U+202E⟩储卡 / Download", label.value)
        assertEquals("Down", label.value.substring(label.ranges.single()))
        val rootMatch = b.parentLabel(MatchHints(pathRanges = listOf(1..4)), labels[b.path])
        assertEquals("/card/Download", rootMatch.value)
        assertEquals("card", rootMatch.value.substring(rootMatch.ranges.single()))
    }

    @Test fun repeatedVolumeLabelsAreNotUsedAsIfTheyWereUnique() {
        val a = doc("/main", "Download")
        val b = doc("/card", "Download")
        val labels = distinctLocations(Page.HOME, listOf(a, b), roots.mapValues { "USB" })
        assertEquals("/main/Download", a.parentLabel(null, labels[a.path]).value)
        assertEquals("/card/Download", b.parentLabel(null, labels[b.path]).value)
        assertTrue(distinctLocations(Page.HOME, listOf(a), roots).isEmpty())
        assertTrue(distinctLocations(Page.FILES, listOf(a, b), roots).isEmpty())
        assertTrue(distinctLocations(Page.TRASH, listOf(a, b), roots).isEmpty())
    }

    @Test fun crumbsKeepWholeButtonsAndDoNotMeasureThousandsOfOffscreenAncestors() {
        assertEquals(0, visibleTrailStart(0, 0, 48, 18) { fail("Empty trail"); 0 })
        assertEquals(0, visibleTrailStart(2, 218, 48, 18) { 100 })
        assertEquals(1, visibleTrailStart(2, 217, 48, 18) { 100 })
        assertEquals(1, visibleTrailStart(3, 284, 48, 18) { 100 })
        assertEquals(2, visibleTrailStart(3, 283, 48, 18) { 100 })
        var measured = 0
        val first = visibleTrailStart(1000, 240, 48, 18) { measured++; 100 }
        assertEquals(999, first)
        assertEquals(3, measured)
    }
}
