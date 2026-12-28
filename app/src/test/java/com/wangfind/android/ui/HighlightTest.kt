package com.wangfind.android.ui

import com.wangfind.android.model.Entry
import com.wangfind.android.model.MatchHints
import org.junit.Assert.*
import org.junit.Test

class HighlightTest {
    @Test fun offsetsFollowVisibleControlEscapesAndNeverSplitSurrogatePairs() {
        val raw = "甲\u202E😀毕业设计.pdf"
        val label = highlightLabel(raw, listOf(1..1, 3..3, 2..2, 4..7))
        assertEquals("甲⟨U+202E⟩😀毕业设计.pdf", label.value)
        assertEquals(listOf("⟨U+202E⟩", "😀", "毕业设计"), label.ranges.map(label.value::substring))
    }

    @Test fun invalidOffsetsCannotStartOutsideTheVisibleOperand() {
        val ranges = listOf(-1..0, 3..1, 0..Int.MAX_VALUE, 3..3, 1..1)
        assertEquals(listOf(1..1), highlightLabel("abc", ranges).ranges)
        assertTrue(highlightLabel("", ranges).ranges.isEmpty())
    }

    @Test fun shortenOnlyAnUnmatchedVolumeAndKeepPathSearchMarks() {
        val entry = Entry("/vol/微信/下载/毕业设计.pdf", "毕业设计.pdf", root = "/vol")
        val hints = MatchHints(pathRanges = listOf(5..6, 8..12))
        val parent = entry.parentLabel(hints)
        assertEquals("微信/下载", parent.value)
        assertEquals(listOf("微信", "下载"), parent.ranges.map(parent.value::substring))
        assertEquals(listOf(0..1), entry.nameLabel(hints).ranges)
        val root = entry.parentLabel(MatchHints(pathRanges = listOf(1..3)))
        assertEquals("/vol/微信/下载", root.value)
        assertEquals(listOf(1..3), root.ranges)
    }

    @Test fun onlyUsePinyinEvidenceSuppliedBySearch() {
        val entry = Entry("/vol/毕业设计.pdf", "毕业设计.pdf")
        assertTrue(entry.nameLabel(null).ranges.isEmpty())
        val hints = MatchHints(nameRanges = listOf(0..3), reason = "拼音首字母")
        assertEquals(listOf(0..3), entry.nameLabel(hints).ranges)
    }

    @Test fun preserveConventionalSuffixesWithoutTreatingDotfilesAsEmptyNames() {
        assertEquals(4, extensionOffset("毕业设计.pdf"))
        assertEquals(6, extensionOffset("报告.tar.gz"))
        assertEquals(2, extensionOffset("目录.文档"))
        for (name in listOf("noExt", ".hidden", "a.", "a.a b", "a.1234567890")) {
            assertEquals(name, -1, extensionOffset(name))
        }
    }
}
