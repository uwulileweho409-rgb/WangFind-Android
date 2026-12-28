package com.wangfind.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectoryTabLabelsTest {
    private val roots = mapOf("/main" to "内部存储", "/card" to "存储卡")

    @Test fun ordinaryNamesAndRootLabelsStayShort() {
        assertEquals(
            listOf("内部存储", "Download", "Documents"),
            directoryTabLabels(listOf("/main", "/main/Download", "/card/Documents"), roots),
        )
    }

    @Test fun distinguishUsingWholeParentsAcrossAnyNumberOfTabs() {
        val tabs = listOf("/main/A/资料", "/main/B/资料", "/main/1/C/资料", "/main/2/C/资料")
        assertEquals(listOf("A/资料", "B/资料", "1/C/资料", "2/C/资料"), directoryTabLabels(tabs, roots))
        assertEquals(
            listOf("课/资料", "备课/资料"),
            directoryTabLabels(listOf("/main/课/资料", "/main/备课/资料"), roots),
        )
    }

    @Test fun identicalFoldersOnDifferentVolumesKeepTheirIdentity() {
        val paths = listOf("/main/资料", "/card/资料")
        assertEquals(listOf("内部存储/资料", "存储卡/资料"), directoryTabLabels(paths, roots))
        assertEquals(listOf("main/资料", "card/资料"), directoryTabLabels(paths, roots.mapValues { "USB" }))
    }

    @Test fun repeatedLocationsGetVisibleOrdinalsEvenForALiteralNumberedFolder() {
        val paths = listOf("/main/资料", "/main/资料", "/main/1 · 资料")
        val names = directoryTabLabels(paths, roots)
        assertEquals(listOf("1 · 资料", "2 · 资料", "3 · 1 · 资料"), names)
        assertEquals(paths.size, names.distinct().size)
    }

    @Test fun controlCharactersNeverHideTheDistinguishingParentOrVolume() {
        val paths = listOf("/main/甲\u202e/资料", "/main/乙/资料", "/card")
        val names = directoryTabLabels(paths, roots + ("/card" to "卡\u202e"))
        assertEquals(listOf("甲⟨U+202E⟩/资料", "乙/资料", "卡⟨U+202E⟩"), names)
        assertTrue(names.none { '\u202e' in it })
    }

    @Test fun chooseWholeCharactersAtTheFirstDifferentFolderOrFinalLetter() {
        val stem = "毕业设计课程答辩完整材料汇总-"
        assertEquals("甲/资料", (stem + "甲/资料").substring(tabSuffixStart(stem + "甲/资料", stem.length)))
        assertEquals("-乙", (stem + "乙").substring(tabSuffixStart(stem + "乙", stem.length)))
        for (end in listOf("📂甲", "e\u0301甲", "👩\u200d💻甲")) {
            val name = stem + end
            assertEquals(end, name.substring(tabSuffixStart(name, name.lastIndex)))
        }
        assertEquals(-1, tabSuffixStart("甲", 1))
    }
}
