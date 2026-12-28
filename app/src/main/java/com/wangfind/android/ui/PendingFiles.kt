package com.wangfind.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import com.wangfind.android.index.isPendingQuery
import com.wangfind.android.model.Action
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Op
import com.wangfind.android.model.Page
import com.wangfind.android.model.UiState

internal const val PENDING_NOTICE =
    "系统尚未确认文件是否写入完成。只能查看属性或定位所在文件夹。"

/** Parsed once for the search field, list and sheets sharing this composition. */
internal val LocalPendingSearch = compositionLocalOf { false }

@Composable
internal fun pendingSearch(state: UiState): Boolean =
    state.page == Page.SEARCH && remember(state.query) { isPendingQuery(state.query) }

/** Properties are rendered locally. Only a single, current, non-picker location may leave the UI. */
internal fun Action.Do.allowedForPending(state: UiState): Boolean {
    if (entries.none { it.pending || it.incompatible }) return true
    val item = entries.singleOrNull() ?: return false
    return state.granted && !state.picking && !item.incompatible && !item.dir &&
        item.pending && op == Op.LOCATE && state.items.contains(item)
}

/**
 * Recheck what a sheet refers to if a refresh happens while it is open. In particular a
 * formerly completed file can acquire a pending marker before the user confirms an action.
 * Scanner-only changes such as last confirmation time do not change the file version.
 */
internal fun Panel.hasChangedTargets(items: List<Entry>): Boolean {
    val before = when (this) {
        is Panel.Menu -> entries
        is Panel.Details -> listOf(item)
        is Panel.Name -> entries
        is Panel.Remove -> entries
        else -> return false
    }
    if (before.isEmpty()) return false
    if (before.size > items.size) return true
    fun same(old: Entry, now: Entry): Boolean = old === now || (
        old.path == now.path && old.root == now.root && old.identity == now.identity &&
            old.pending == now.pending && old.incompatible == now.incompatible &&
            old.dir == now.dir && old.size == now.size && old.modified == now.modified
    )
    if (before.size == 1) return items.none { same(before.first(), it) }
    val expected = before.associateByTo(HashMap<String, Entry>()) { it.path }
    for (item in items) {
        val previous = expected.remove(item.path) ?: continue
        if (!same(previous, item)) return true
        if (expected.isEmpty()) return false
    }
    return true
}
