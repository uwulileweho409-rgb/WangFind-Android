package com.wangfind.android.jobs

import com.wangfind.android.Overlay
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Page
import com.wangfind.android.model.UiState
import com.wangfind.android.storage.Boundaries

/** A second-pane action belongs to the exact selection and destination shown to the user.
 * The operation queue still validates filesystem identity and permissions at execution time.
 */
internal class AlternatePaste(
    val path: String, val cut: Boolean, val entries: List<Entry>, private val session: Long
) {
    fun matches(
        state: UiState, pane: Overlay, clipboard: List<Entry>, permissionSession: Long
    ): Boolean = session == permissionSession && entries === clipboard &&
        cut == state.cut && entries.size == state.clipboard &&
        path == pane.alternate && available(state, pane)

    companion object {
        fun available(state: UiState, pane: Overlay): Boolean =
            state.granted && !state.picking && !state.selecting && state.selected.isEmpty() &&
                state.page == Page.FILES && state.job == null && state.clipboard > 0 &&
                pane.dual && !pane.tasks && pane.result == null && pane.error == null && !pane.loading &&
                pane.alternate.isNotEmpty() && state.roots.keys.any { Boundaries.within(pane.alternate, it) }
    }
}
