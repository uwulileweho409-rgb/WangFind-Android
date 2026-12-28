package com.wangfind.android.ui

import com.wangfind.android.model.Action
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Filter
import com.wangfind.android.model.MatchHints
import com.wangfind.android.model.Op
import com.wangfind.android.model.Page
import com.wangfind.android.model.Sort
import com.wangfind.android.model.UiState
import org.junit.Assert.*
import org.junit.Test

class SearchFrameTest {
    private val pdf = Entry("/synthetic/毕业设计.pdf", "毕业设计.pdf", ext = "pdf")
    private val result = UiState(
        page = Page.SEARCH, granted = true, query = "bysj", items = listOf(pdf),
        hints = mapOf(pdf.path to MatchHints(nameRanges = listOf(0..3), reason = "拼音首字母")),
        selected = setOf(pdf.path), sort = Sort.NEWEST, more = true,
    )
    private val operations = listOf(
        Action.Do(Op.OPEN, result.items), Action.Do(Op.LOCATE, result.items),
        Action.Do(Op.TRASH, result.items), Action.Select(result.selected), Action.Browse("/synthetic"),
        Action.SelectAll(invert = true), Action.More, Action.FinishPicking,
    )

    @Test fun staleRowsHintsSelectionAndPagingAreHiddenDuringLoadAndOnFailure() {
        val frame = SearchFrame()
        for (state in listOf(
            result.copy(query = "概率", loading = true),
            result.copy(query = "概率", error = "读取失败"),
        )) {
            val presented = frame.display(state)
            assertTrue(presented.items.isEmpty())
            assertTrue(presented.selected.isEmpty())
            assertTrue(presented.hints.isEmpty())
            assertFalse(presented.more)
            assertEquals(state.query, presented.query)
            assertEquals(state.error, presented.error)
            for (operation in operations) frame.route(state, operation) { fail("Stale operation $it") }
        }
    }

    @Test fun aPageAppendCanKeepOnlyTheIdenticalCommittedList() {
        val frame = SearchFrame()
        frame.committed(result)
        val paging = result.copy(loading = true, more = false)
        assertSame(paging, frame.display(paging))
        val action = Action.Do(Op.LOCATE, result.items)
        val sent = mutableListOf<Action>()
        frame.route(paging, action) { sent += it }
        assertEquals(listOf(action), sent)
        val replacement = paging.copy(items = ArrayList(paging.items))
        assertEquals(paging.items, replacement.items)
        assertNotSame(paging.items, replacement.items)
        assertTrue(frame.display(replacement).items.isEmpty())
        frame.committed(replacement)
        assertTrue(frame.display(replacement).items.isEmpty())
    }

    @Test fun changingCriteriaInvalidatesTheOldCallbackBeforeParentRecomposition() {
        for (change in listOf(
            Action.Search("毕业"), Action.ApplyFilter(Filter(kind = "图片")),
            Action.Order(Sort.SIZE), Action.ToggleHidden,
        )) {
            val frame = SearchFrame()
            frame.committed(result)
            val sent = mutableListOf<Action>()
            frame.route(result, change) { sent += it }
            operations.forEach { old -> frame.route(result, old) { sent += it } }
            frame.route(result, Action.Search("毕业设计")) { sent += it }
            assertEquals(listOf(change, Action.Search("毕业设计")), sent)
        }
    }

    @Test fun disposingSearchDropsRetainedRowsAndCannotOpenThePreviousSelection() {
        val frame = SearchFrame()
        frame.committed(result)
        frame.invalidate()
        assertTrue(frame.display(result.copy(loading = true)).items.isEmpty())
        operations.forEach { old -> frame.route(result, old) { fail("Detached operation $it") } }
    }
}
