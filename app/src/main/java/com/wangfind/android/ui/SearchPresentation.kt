package com.wangfind.android.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.wangfind.android.index.QueryComposer
import com.wangfind.android.model.Action
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Page
import com.wangfind.android.model.UiState
import com.wangfind.android.model.boundedSearch
import kotlinx.coroutines.delay

internal const val SEARCH_FEEDBACK_MS = 120L
internal val UiState.searching: Boolean get() = query.isNotBlank() || filter.active

/**
 * One instance per query, filter and ordering. A page append keeps the accepted list instance.
 * A replacement must finish before its rows can be used. Invalidate callbacks immediately on
 * input, before the next composition disposes the previous list or its bottom sheet.
 */
internal class SearchFrame {
    private var accepted: List<Entry>? = null
    private var current = true

    fun display(state: UiState): UiState {
        if (!state.loading && state.error.isNullOrBlank()) return state
        if (current && accepted === state.items) return state
        return state.copy(items = emptyList(), hints = emptyMap(), selected = emptySet(), more = false)
    }

    fun committed(state: UiState) {
        if (!state.loading && state.error.isNullOrBlank()) {
            accepted = state.items
            current = true
        }
    }

    fun invalidate() {
        current = false
        accepted = null
    }

    fun route(state: UiState, action: Action, send: (Action) -> Unit) {
        when (action) {
            is Action.Search -> if (action.query.boundedSearch() != state.query ||
                action.clearFilters && state.filter.active) invalidate()
            is Action.ApplyFilter -> if (action.filter != state.filter) invalidate()
            is Action.Order -> if (action.sort != state.sort) invalidate()
            Action.ToggleHidden -> invalidate()
            // A dialog owns its selection, including when the next page is empty.
            // Only stale search contexts or unbound rows during loading are blocked.
            is Action.Do -> if (!current || (accepted == null &&
                (state.loading || !state.error.isNullOrBlank()) && action.entries.any { it.identity.isBlank() })) return
            is Action.Browse, is Action.Select, is Action.SelectAll,
            Action.FinishPicking, Action.More -> if (!current ||
                ((state.loading || !state.error.isNullOrBlank()) && accepted !== state.items)
            ) return
            else -> Unit
        }
        send(action)
    }
}

@Composable
internal fun rememberSearchFrame(state: UiState): SearchFrame? {
    if (state.page != Page.SEARCH || !state.granted) return null
    val frame = remember(state.query, state.filter, state.sort, state.showHidden, state.roots, state.picking) {
        SearchFrame()
    }
    SideEffect { frame.committed(state) }
    DisposableEffect(frame) { onDispose { frame.invalidate() } }
    return frame
}

@Composable
internal fun showLoading(state: UiState): Boolean {
    if (state.page != Page.SEARCH || !state.loading) return state.loading
    // Never debounce the input itself. Cancel only the delayed visual feedback.
    var visible by remember(state.query, state.filter, state.sort, state.showHidden) { mutableStateOf(false) }
    LaunchedEffect(state.query, state.filter, state.sort, state.showHidden) {
        delay(SEARCH_FEEDBACK_MS)
        visible = true
    }
    return visible
}

/**
 * Only for stateless navigation, filter and display controls. File/selection/menu callbacks
 * must stay bound to their originating SearchFrame so a stale action can be rejected.
 */
@Composable
internal fun <T> rememberToolCallback(callback: (T) -> Unit): (T) -> Unit {
    val current = rememberUpdatedState(callback)
    return remember { { value: T -> current.value(value) } }
}

@Composable
internal fun SearchFilters(state: UiState, send: (Action) -> Unit, show: (Panel) -> Unit) {
    val focus = LocalFocusManager.current
    FiltersRow(
        state.filter, { send(Action.ApplyFilter(it)) }, { focus.clearFocus(); show(Panel.Filters) },
        search = true, sizeLabel = remember(state.query) { activeSizeLabel(state.query) },
        chooseSize = { focus.clearFocus(); show(Panel.Size) },
        sourceLabels = emptyList(),
        command = { field ->
            focus.clearFocus()
            val index = field?.let {
                QueryComposer.prefix(state.query)?.takeIf { it.field == field }?.index
                    ?: QueryComposer.parts(state.query).singleOrNull { it.field == field }?.index
            }
            show(Panel.Commands(field, index))
        },
    )
    QueryTokens(state, send) { focus.clearFocus(); show(it) }
}

@Composable
internal fun PinnedSearchTools(
    state: UiState,
    availableHeight: Dp,
    startSelection: () -> Unit,
    send: (Action) -> Unit,
    show: (Panel) -> Unit,
) {
    // A bounded scrolling area lets expanded quick filters fit above the IME even at 200%.
    val scroll = rememberScrollState()
    Column(
        Modifier.fillMaxWidth().heightIn(max = (availableHeight * .46f).coerceAtMost(260.dp)).verticalScroll(scroll),
    ) {
        SearchFilters(state, send, show)
        if (state.searching) ResultsHeader(state, startSelection, send, show)
    }
}
