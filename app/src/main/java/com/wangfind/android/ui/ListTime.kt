package com.wangfind.android.ui

import com.wangfind.android.model.Entry
import com.wangfind.android.model.Page
import com.wangfind.android.model.Sort

/** Home and search date filters both use event_time. Use the same clock for their
 * rows unless the user explicitly ranks by modification time. The details sheet
 * retains the separate system registration, discovery and modification times. */
internal fun Entry.listTime(page: Page, sort: Sort): String? {
    if (page == Page.TRASH) return if (seen > 0) "移入于 ${dateText(seen)}" else null
    if (page != Page.HOME && page != Page.SEARCH) return if (modified > 0) dateText(modified) else null
    if (sort == Sort.MODIFIED) return if (modified > 0) "修改 ${dateText(modified)}" else null

    // eventTime preserves a historical file's original date even after a later
    // edit or MediaStore rescan. Never label discovery as a download time.
    val time = eventTime
    if (time <= 0) return if (baseline) "历史 · 时间未知" else null
    val date = dateText(time)
    return when {
        baseline -> "历史 · $date"
        added > 0 -> date
        seen > 0 -> "发现 $date"
        else -> "修改 $date"
    }
}
