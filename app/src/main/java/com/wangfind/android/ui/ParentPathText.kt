package com.wangfind.android.ui

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints

/** Null keeps the ordinary Text path, including a short single folder such as
 * Download. Otherwise retain at least this many UTF-16 units before an omission. */
internal fun parentPrefixToKeep(label: String, root: String, location: LocationLabel?): Int? {
    val slash = label.lastIndexOf('/')
    if (slash <= 0 || slash == label.lastIndex || location?.canShorten == false || "⟨U+" in label) return null
    val prefix = when {
        label.startsWith('/') -> {
            // A shared ancestor was restored for a match. The physical root
            // alone does not distinguish two files on the same volume.
            if (location != null && location.skip > 0 && location.prefix.isEmpty()) return null
            val physical = displayText(root.trimEnd('/')) + "/"
            if (physical.length <= 1 || !label.startsWith(physical)) return null
            physical.length
        }
        location == null -> 0
        location.prefix.isNotEmpty() -> displayText(location.prefix).length
        else -> label.indexOf('/') + 1
    }
    return prefix.takeIf { it <= slash }
}

/** Try at most two candidates after an actual overflow. Preserve the final
 * directory, styling and every highlighted range. Never cut a component. */
internal fun <T : Any> compactParent(
    full: AnnotatedString,
    required: Int,
    accept: (AnnotatedString) -> T?,
): T? {
    val last = full.text.lastIndexOf('/') + 1
    if (required !in 0 until last || last >= full.length) return null
    fun attempt(end: Int): T? {
        if (end >= last || full.spanStyles.any { it.start < last && it.end > end }) return null
        return accept(buildAnnotatedString {
            if (end > 0) append(full.subSequence(0, end))
            append("…/")
            append(full.subSequence(last, full.length))
        })
    }
    return if (required > 0) attempt(required) else attempt(full.text.indexOf('/') + 1) ?: attempt(0)
}

internal fun TextMeasurer.measureParent(
    original: AnnotatedString,
    required: Int,
    style: TextStyle,
    lines: Int,
    bounds: Constraints,
): TextLayoutResult {
    val full = measure(
        text = original, style = style, maxLines = lines, overflow = TextOverflow.Ellipsis,
        constraints = bounds,
    )
    if (!full.hasVisualOverflow && (full.lineCount == 0 || !full.isLineEllipsized(full.lineCount - 1))) return full
    return compactParent(original, required) { candidate ->
        measure(text = candidate, style = style, maxLines = lines, constraints = bounds)
            .takeUnless { it.hasVisualOverflow }
    } ?: full
}
