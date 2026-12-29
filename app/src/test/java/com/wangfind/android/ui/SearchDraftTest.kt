package com.wangfind.android.ui

import com.wangfind.android.model.Entry
import com.wangfind.android.model.MatchHints
import com.wangfind.android.model.Page
import com.wangfind.android.model.Progress
import com.wangfind.android.model.UiState
import org.junit.Assert.*
import org.junit.Test

class SearchDraftTest {
    private val row = Entry("/synthetic/by.pdf", "by.pdf")
    private val old = UiState(
        page = Page.SEARCH, query = "b", granted = true, items = listOf(row),
        hints = mapOf(row.path to MatchHints(reason = "拼音")),
        selected = setOf(row.path), more = true, scan = Progress("检查文件"),
        job = Progress("正在复制", ticketId = 42L), retryTicketId = 41L,
    )

    @Test fun skippedEchoesCannotSupplyFilesHintsOrSelectionForTheNewTitle() {
        for (prefix in listOf(listOf("b", "by", "bys"), listOf("b", "bys"), listOf("by"))) {
            val draft = SearchDraft(old.query)
            for (text in listOf("by", "bys", "bysj")) draft.edit(text)
            for (answer in prefix) {
                val delayed = old.copy(query = answer)
                val shown = draft.display(delayed)
                assertEquals("bysj", shown.query)
                assertTrue(shown.loading)
                assertFalse(shown.more)
                assertTrue(shown.items.isEmpty() && shown.hints.isEmpty() && shown.selected.isEmpty())
                assertSame(old.job, shown.job)
                assertSame(old.scan, shown.scan)
                assertEquals(41L, requireNotNull(shown.retryTicketId))
                draft.committed(answer)
            }
            val confirmed = old.copy(query = "bysj", items = emptyList(), selected = emptySet())
            assertSame(confirmed, draft.display(confirmed))
            draft.committed(confirmed.query)
            val external = old.copy(query = "by")
            assertSame(external, draft.display(external))
        }
    }

    @Test fun clearBeforeAnEchoAndFurtherTypingAreDistinctEdits() {
        val draft = SearchDraft("")
        draft.edit("毕业")
        draft.edit("")
        draft.committed("")
        assertEquals("", draft.display(old.copy(query = "毕业")).query)
        draft.committed("毕业")
        draft.edit("概率")
        assertEquals("概率", draft.display(old.copy(query = "")).query)
        draft.committed("")
        assertEquals("概率", draft.display(old.copy(query = "")).query)
        draft.committed("概率")
        assertEquals("毕业", draft.display(old.copy(query = "毕业")).query)
    }
}
