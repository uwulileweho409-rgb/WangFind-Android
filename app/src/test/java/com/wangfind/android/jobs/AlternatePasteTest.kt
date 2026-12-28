package com.wangfind.android.jobs

import com.wangfind.android.Overlay
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Page
import com.wangfind.android.model.Progress
import com.wangfind.android.model.UiState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AlternatePasteTest {
    private val entries = listOf(Entry("/v/first", "first"))
    private val state = UiState(
        granted = true, page = Page.FILES, roots = mapOf("/v" to "测试卷"), clipboard = 1, cut = true
    )
    private val pane = Overlay(dual = true, alternate = "/v/second")
    private val proposal = AlternatePaste(pane.alternate, true, entries, 7)

    @Test fun confirmationIsTiedToExactFilesDestinationAndPermissionSession() {
        assertTrue(proposal.matches(state, pane, entries, 7))
        assertFalse(proposal.matches(state, pane, entries.toMutableList(), 7))
        assertFalse(proposal.matches(state, pane, listOf(Entry("/v/third", "third")), 7))
        assertFalse(proposal.matches(state, pane, entries, 8))
        assertFalse(proposal.matches(state, pane.copy(alternate = "/v/third"), entries, 7))
        assertFalse(proposal.matches(state.copy(cut = false), pane, entries, 7))
        assertTrue(AlternatePaste(pane.alternate, false, entries, 7)
            .matches(state.copy(cut = false), pane, entries, 7))
    }

    @Test fun offlineWrongVolumeOrBusyPaneCannotStartOperations() {
        for (changed in listOf(
            pane.copy(error = "不可用"), pane.copy(loading = true), pane.copy(tasks = true),
            pane.copy(dual = false), pane.copy(alternate = "/vv"), pane.copy(alternate = "")
        )) assertFalse(AlternatePaste.available(state, changed))
        for (changed in listOf(
            state.copy(granted = false), state.copy(job = Progress("写入中")), state.copy(picking = true),
            state.copy(selecting = true), state.copy(selected = setOf("/v/a")), state.copy(clipboard = 0),
            state.copy(page = Page.SEARCH), state.copy(roots = emptyMap())
        )) assertFalse(AlternatePaste.available(changed, pane))
    }
}
