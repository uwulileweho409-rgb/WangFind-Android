package com.wangfind.android.ui

import com.wangfind.android.model.Entry
import com.wangfind.android.model.ListDensity
import com.wangfind.android.model.Page
import com.wangfind.android.model.Sort
import com.wangfind.android.model.UiState

internal data class DirectoryKey(
    val directory: String,
    val tab: Int,
    val sort: Sort,
    val hidden: Boolean,
    val grid: Boolean,
    val density: ListDensity,
)

internal fun UiState.directoryKey(): DirectoryKey? =
    if (page != Page.FILES || path.isEmpty()) null
    else DirectoryKey(path, tabIds.getOrNull(tab) ?: tab, sort, showHidden, grid, density)

internal data class DirectoryMark(val anchor: String, val index: Int, val pixels: Int)

internal data class Landing(val index: Int, val pixels: Int, val highlight: String? = null)

/** Session-only LRU. Keep a single anchor per directory, never the file list or scroll controller. */
internal class DirectoryMemory(private val capacity: Int = 48) {
    private val anchors = LinkedHashMap<DirectoryKey, DirectoryMark>(capacity, .75f, true)

    fun save(key: DirectoryKey, mark: DirectoryMark?) {
        if (mark == null) {
            anchors.remove(key)
            return
        }
        if (mark.anchor.substringBeforeLast('/', "") != key.directory.trimEnd('/')) return
        anchors[key] = mark
        while (anchors.size > capacity) anchors.remove(anchors.keys.first())
    }

    fun restore(key: DirectoryKey, items: List<Entry>, focusedPath: String?): Landing? {
        if (items.isEmpty()) return null
        if (focusedPath != null) {
            val i = items.indexOfFirst { it.path == focusedPath }
            if (i >= 0) return Landing(i, 0, focusedPath)
        }
        val mark = anchors[key] ?: return null
        val i = items.indexOfFirst { it.path == mark.anchor }
        if (i >= 0) return Landing(i, mark.pixels.coerceAtLeast(0))
        // The old anchor may be gone or beyond the first loaded page. Don't fetch pages in a loop.
        return Landing(mark.index.coerceIn(0, items.lastIndex), 0)
    }
}
