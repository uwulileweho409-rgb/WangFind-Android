package com.wangfind.android.ui

import com.wangfind.android.storage.SourceRule
import org.junit.Assert.*
import org.junit.Test

class SourceFilterLabelsTest {
    @Test fun configuredIndexedAndSelectedLabelsRemainAvailableWithoutDuplicates() {
        val rules = listOf(
            SourceRule("one", "资料应用", packageName = "com.example.docs", icon = "📄"),
            SourceRule("two", "资料应用", directory = "Download/Docs", icon = "📁"),
            SourceRule("three", "云端", directory = "Download/Cloud"),
        )
        val labels = sourceFilterLabels(
            recognized = listOf("资料应用", "已识别应用", "", "全部"),
            selected = "已删除的旧规则", rules = rules,
        )
        assertTrue(labels.containsAll(listOf("资料应用", "已识别应用", "云端", "已删除的旧规则")))
        assertEquals(1, labels.count { it == "资料应用" })
        assertFalse(labels.contains(""))
        assertFalse(labels.contains("全部"))
        assertEquals("📄", sourceFilterIcons(rules)["资料应用"])
        assertFalse(sourceFilterIcons(rules).containsKey("云端"))
    }
}
