package com.wangfind.android.ui

import com.wangfind.android.model.Entry
import com.wangfind.android.model.Page

/** Omit only a shared ancestor, never the differing directory or volume. */
internal data class LocationLabel(
    val skip: Int,
    val prefix: String = "",
    // With three or more names two rows may share the same first and last
    // directory despite a different middle. Never hide that distinction.
    val canShorten: Boolean = false,
)

/**
 * Compute labels only for repeated names among currently loaded rows. No filesystem calls,
 * path resolution or database work. Absolute paths remain the keys for callbacks.
 */
internal fun distinctLocations(
    page: Page,
    entries: List<Entry>,
    roots: Map<String, String>,
): Map<String, LocationLabel> {
    if (entries.size < 2 || page == Page.FILES || page == Page.TRASH ||
        page == Page.STORAGE || page == Page.SETTINGS
    ) return emptyMap()
    val seen = HashMap<String, Entry>()
    val collisions = HashMap<String, MutableList<Entry>>()
    for (entry in entries) {
        val first = seen.putIfAbsent(entry.name, entry) ?: continue
        collisions.getOrPut(entry.name) { mutableListOf(first) }.add(entry)
    }
    if (collisions.isEmpty()) return emptyMap()

    val labels = HashMap<String, LocationLabel>()
    for (group in collisions.values) {
        if (group.all { it.root == group.first().root }) {
            val common = group.asSequence().map { it.path.substringBeforeLast('/', "") }
                .reduce { prefix, parent -> prefix.commonPrefixWith(parent) }
            val label = LocationLabel(common.lastIndexOf('/') + 1, canShorten = group.size == 2)
            for (entry in group) labels[entry.path] = label
        } else {
            for (entry in group) {
                val parent = entry.path.substringBeforeLast('/', "")
                val root = entry.root.trimEnd('/')
                // Unknown, repeated or inconsistent volume names must not hide the physical path.
                val volume = roots[entry.root]?.takeIf { name ->
                    name.isNotBlank() && roots.values.count { it == name } == 1
                }
                val label = when {
                    root.isEmpty() || volume == null -> LocationLabel(0)
                    parent == root -> LocationLabel(root.length, volume)
                    parent.startsWith("$root/") -> LocationLabel(root.length + 1, "$volume / ")
                    else -> LocationLabel(0)
                }
                labels[entry.path] = if (group.size == 2) label.copy(canShorten = true) else label
            }
        }
    }
    return labels
}
