package com.wangfind.android.ui

import java.text.BreakIterator
import java.util.Locale

/** Keep ordinary titles short. For matching names retain just enough parent
 * components to distinguish the tabs, including a volume name if necessary.
 * Identical locations may be open twice. Prefix their tab numbers before
 * ellipsis, including in the separate close action. Paths stay unchanged. */
internal fun directoryTabLabels(tabs: List<String>, roots: Map<String, String>): List<String> {
    val names = tabs.map { path ->
        displayText(roots[path] ?: path.substringAfterLast('/')).ifBlank { "文件" }
    }
    if (names.distinct().size == names.size) return names

    // Repeated volume labels are not reliable qualifiers. Fall back to the physical path.
    val uniqueRoots = roots.filterValues { label ->
        label.isNotBlank() && roots.values.count { it == label } == 1
    }
    val paths = tabs.map { raw ->
        val root = uniqueRoots.keys.filter { raw == it || raw.startsWith(it.trimEnd('/') + "/") }
            .maxByOrNull { it.length }
        if (root == null || raw.startsWith("content://")) displayText(raw)
        else displayText(uniqueRoots.getValue(root) + raw.removePrefix(root.trimEnd('/')))
    }
    val qualified = names.mapIndexed { index, name ->
        val full = paths[index]
        val common = paths.indices.asSequence()
            .filter { it != index && names[it] == name && paths[it] != full }
            .maxOfOrNull { full.commonSuffixWith(paths[it]).length }
        if (common == null) name else full.substring(full.lastIndexOf('/', full.lastIndex - common) + 1)
    }
    if (qualified.distinct().size == qualified.size) return qualified
    // A real folder can itself be named "1 · 资料". Number the entire strip
    // if qualifying the names still leaves a collision.
    return qualified.mapIndexed { index, label -> "${index + 1} · $label" }
}

/** The suffix fitter needs a nonempty prefix and at least two trailing code units.
 * Choose a whole character just before a difference in the last character. */
internal fun tabSuffixStart(name: String, shared: Int): Int {
    val target = minOf(shared, name.lastIndex - 1)
    if (target <= 0) return -1
    val boundaries = BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(name) }
    var split = boundaries.preceding(target + 1)
    while (split > 0 && (name[split - 1] == '\u200d' || name[split] == '\u200d')) {
        split = boundaries.preceding(split)
    }
    return if (split > 0) split else -1
}
