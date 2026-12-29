package com.wangfind.android.model

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val MAX_SELECTED = 2000
internal const val MAX_ATTACHMENTS = 128
internal class SelectionLimit : Exception()
internal class SelectionChanged : Exception()

/** Construct an isolated selection. A cancellation, overflow or changed page never returns a partial set. */
internal suspend fun selectAcrossPages(
    selection: Set<String>,
    invert: Boolean,
    first: List<Entry>,
    hasMore: Boolean,
    accept: (Entry) -> Boolean,
    load: suspend () -> Pair<List<Entry>, Boolean>
): Pair<List<Entry>, Set<String>> {
    val snapshot = LinkedHashMap<String, Entry>()
    var rows = first
    var more = hasMore
    while (true) {
        currentCoroutineContext().ensureActive()
        if (rows.isEmpty() && more) throw SelectionChanged()
        for (entry in rows) {
            if (snapshot.put(entry.path, entry) != null) throw SelectionChanged()
            if (snapshot.size > MAX_SELECTED) throw SelectionLimit()
        }
        if (!more) break
        val page = load()
        rows = page.first
        more = page.second
    }
    currentCoroutineContext().ensureActive()
    val paths = snapshot.values.filter { !it.pending && accept(it) && (!invert || it.path !in selection) }
        .mapTo(linkedSetOf()) { it.path }
    return snapshot.values.toList() to paths
}
