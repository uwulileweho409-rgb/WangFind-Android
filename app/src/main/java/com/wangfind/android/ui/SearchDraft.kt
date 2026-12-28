package com.wangfind.android.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.wangfind.android.model.UiState
import com.wangfind.android.model.boundedSearch

/** Keep the field, result label and row actions on the same query while StateFlow catches up. */
internal class SearchDraft(initial: String) {
    private var visible by mutableStateOf(initial)
    private var received = initial
    private val superseded = ArrayDeque<String>()

    fun edit(query: String) {
        val next = query.boundedSearch()
        if (visible == next) return
        if (visible != received) superseded.addLast(visible)
        visible = next
    }

    fun display(state: UiState): UiState {
        // A change outside this editor (for example restored state) is authoritative.
        if (state.query == visible || state.query != received && state.query !in superseded) return state
        return state.copy(
            query = visible, loading = true, error = null,
            items = emptyList(), hints = emptyMap(), selected = emptySet(), more = false,
        )
    }

    fun committed(query: String) {
        // Returning to the original text (especially a clear before the first echo)
        // can produce the exact same screen while intermediate edits are still in flight.
        if (query == received) return
        received = query
        if (query != visible) {
            // StateFlow can skip several intermediate queries in one frame.
            while (superseded.isNotEmpty()) if (superseded.removeFirst() == query) return
            visible = query
        }
        superseded.clear()
    }
}
