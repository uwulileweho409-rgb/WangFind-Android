package com.wangfind.android.ui

import com.wangfind.android.model.Entry
import com.wangfind.android.model.Page
import com.wangfind.android.model.Sort
import com.wangfind.android.model.UiState

/**
 * A presentation hint, never an attribution or a mutation target. The first file stays visible
 * with its normal actions. Every expanded child is still the original file from this exact page.
 */
internal data class ArrivalKey(val firstPath: String, val seen: Long)
internal data class ArrivalGroup(
    val key: ArrivalKey,
    val folder: String,
    val count: Int,
    val expanded: Boolean
)
internal data class InboxRows(
    val items: List<Entry>,
    val groups: Map<String, ArrivalGroup> = emptyMap(),
    val historyHidden: Boolean = false
) {
    val folded: Boolean get() = groups.values.any { !it.expanded }
}

private const val MIN_BATCH = 5
private const val HISTORY_PREVIEW = 3
private const val SEEN_WINDOW = 30_000L
private const val DATE_WINDOW = 90_000L

/**
 * Only consecutive arrivals in the same folder and from the same reported source can fold.
 * The time windows cover the whole group, not a chain of adjacent pairs. Both first-seen
 * and event times must agree, so a long offline backlog cannot become one invented download.
 */
internal fun inboxRows(
    state: UiState, choosing: Boolean, expanded: Set<ArrivalKey>, showHistory: Boolean = false,
): InboxRows {
    val items = state.items
    if (items.size <= HISTORY_PREVIEW || state.page != Page.HOME || choosing || state.picking || state.grid ||
        state.filter.active || state.sort != Sort.NEWEST || state.selected.isNotEmpty()) return InboxRows(items)

    fun Entry.ready() = !dir && !baseline && !pending && !hidden && !incompatible &&
        seen > 0 && eventTime > 0 && root.isNotBlank() && path.startsWith("$root/")

    val visible = ArrayList<Entry>(items.size)
    val groups = linkedMapOf<String, ArrivalGroup>()
    var history = 0
    var start = 0
    while (start < items.size) {
        val first = items[start]
        // A backdated arrival can sort after existing files. Never take just the
        // first three rows or merge a batch across even a hidden baseline file.
        if (!showHistory && first.baseline && ++history > HISTORY_PREVIEW) {
            start++
            continue
        }
        visible.add(first)
        if (!first.ready()) {
            start++
            continue
        }
        val folder = first.path.substringBeforeLast('/')
        var min = first.seen
        var max = first.seen
        var end = start + 1
        while (end < items.size) {
            val next = items[end]
            if (!next.ready() || next.root != first.root || next.source != first.source ||
                next.path.substringBeforeLast('/') != folder ||
                first.eventTime - next.eventTime !in 0L..DATE_WINDOW) break
            min = minOf(min, next.seen)
            max = maxOf(max, next.seen)
            if (max - min > SEEN_WINDOW) break
            end++
        }
        val count = end - start
        val key = ArrivalKey(first.path, first.seen)
        if (count >= MIN_BATCH) {
            val label = if (folder == first.root) state.roots[first.root] ?: folder else folder.substringAfterLast('/')
            groups[first.path] = ArrivalGroup(key, label, count, key in expanded)
        }
        if (count < MIN_BATCH || key in expanded) {
            for (i in start + 1 until end) visible.add(items[i])
        }
        start = end
    }
    val hidden = history > HISTORY_PREVIEW
    return if (!hidden && groups.isEmpty()) InboxRows(items) else InboxRows(visible, groups, hidden)
}
