package com.wangfind.android

import com.wangfind.android.model.Entry
import com.wangfind.android.model.Filter
import com.wangfind.android.model.MatchHints
import com.wangfind.android.model.Page
import com.wangfind.android.model.UiState
import org.junit.Assert.*
import org.junit.Test

class SourceFilterTransitionTest {
    private val current = Filter(from = 100L, until = 900L, kind = "文档",
        source = "旧应用名称", label = "最近")
    private val item = Entry("/synthetic/Download/Acme/a.pdf", "a.pdf", source = current.source)
    private val shown = UiState(page = Page.HOME, granted = true,
        roots = mapOf("/synthetic" to "测试"), path = "/synthetic",
        query = "报告", filter = current, items = listOf(item),
        hints = mapOf(item.path to MatchHints(reason = "来源")),
        selected = setOf(item.path), more = true)

    @Test fun renameOrDeleteClearsStaleSourceResultsAndOnlyTheSourceCriterion() {
        for (page in listOf(Page.HOME, Page.SEARCH)) {
            val before = shown.copy(page = page)
            val after = before.withoutSourceFilter(hasRoots = true)
            assertEquals(current.copy(source = ""), after.filter)
            assertEquals(before.page, after.page)
            assertEquals(before.query, after.query)
            assertEquals(before.path, after.path)
            assertEquals(before.roots, after.roots)
            assertTrue(after.items.isEmpty())
            assertTrue(after.hints.isEmpty())
            assertTrue(after.selected.isEmpty())
            assertFalse(after.more)
            assertTrue(after.loading)
        }
    }

    @Test fun savingWhileStorageUnavailablePreservesTheExistingErrorAndNoOldRows() {
        val before = shown.copy(granted = false, roots = emptyMap(), loading = false,
            error = "存储授权暂时不可用")
        val after = before.withoutSourceFilter(hasRoots = false)
        assertEquals(current.copy(source = ""), after.filter)
        assertEquals(before.error, after.error)
        assertFalse(after.loading)
        assertTrue(after.items.isEmpty())
        assertTrue(after.hints.isEmpty())
        assertTrue(after.selected.isEmpty())
        assertFalse(after.more)
    }
}
