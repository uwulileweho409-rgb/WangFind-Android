package com.wangfind.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import com.wangfind.android.conflictWith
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

/** A hidden row is not evidence of a missing file. Compare only explicit contrary facts. */
internal fun Panel.targetConflict(items: List<Entry>): Entry? = when (this) {
    is Panel.Menu -> entries
    is Panel.Details -> listOf(item)
    is Panel.Name -> entries
    is Panel.Remove -> entries
    else -> emptyList()
}.conflictWith(items)
