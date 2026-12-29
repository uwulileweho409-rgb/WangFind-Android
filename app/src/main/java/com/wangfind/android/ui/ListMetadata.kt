package com.wangfind.android.ui

import com.wangfind.android.model.Entry
import com.wangfind.android.model.MatchHints
import com.wangfind.android.model.Page
import com.wangfind.android.model.Sort

internal data class ListMetadata(val value: String, val ranges: List<IntRange>, val sizeRange: IntRange?)

/** Highlight evidence from the index, never coincidental letters in MB or in dates. */
internal fun Entry.listMetadata(
    page: Page, sort: Sort, hints: MatchHints?, enlarged: Boolean
): ListMetadata {
    val text = StringBuilder()
    val showOrigin = !dir && (page == Page.HOME || page == Page.SEARCH)
    val clock = listTime(page, sort)
    // Keep spaces inside dates and sizes intact. A numeric date needs a
    // break opportunity after the dot. A CJK label can break before itself.
    val separator = when {
        !showOrigin -> "  ·  "
        enlarged && !clock.isNullOrEmpty() && !clock[0].isDigit() -> "·"
        else -> "\u200a·\u200a"
    }
    var sourceMark: IntRange? = null
    fun part(value: String) {
        if (text.isNotEmpty()) text.append(separator)
        text.append(value)
    }
    val reason = hints?.reason.orEmpty()
    if (!enlarged && page == Page.SEARCH && reason.isNotBlank()) part(displayText(reason))
    if (page == Page.DUPLICATES && evidence.isNotBlank()) part(displayText(evidence))
    if (incompatible) part("类型不符") else if (pending) part("待确认")
    if (showOrigin) {
        val origin = if (source == "未知" || source.isBlank()) "来源未知" else source
        part(origin)
        if (page == Page.SEARCH && hints?.sourceMatched == true && source.isNotBlank()) {
            sourceMark = (text.length - source.length) until text.length
        }
    }
    var sizeRange: IntRange? = null
    if (!dir) {
        val formatted = bytes(size)
        part(formatted)
        if (enlarged && showOrigin && size >= 0) sizeRange = (text.length - formatted.length) until text.length
    }
    // Directory rows show modification even when sorted by arrival.
    if (clock != null) {
        if (page == Page.FILES) {
            part("修改 ")
            text.append(clock)
        } else part(clock)
    }
    return ListMetadata(text.toString(), listOfNotNull(sourceMark), sizeRange)
}
