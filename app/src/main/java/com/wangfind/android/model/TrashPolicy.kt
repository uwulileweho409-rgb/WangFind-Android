package com.wangfind.android.model

/** Browser maps a verified receipt to its slot id. Older or unbound rows are restore-only. */
internal fun List<Entry>.mayPurge(): Boolean = isNotEmpty() && all { entry ->
    entry.path.isNotBlank() && entry.path != "lost" && entry.identity == entry.path &&
        !entry.incompatible && !entry.pending
}
