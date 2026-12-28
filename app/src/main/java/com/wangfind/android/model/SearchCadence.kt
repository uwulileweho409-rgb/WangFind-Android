package com.wangfind.android.model

/**
 * Owned by the main thread. The first edit after a pause can use the worker
 * immediately. Only group rapid consecutive edits. Never retain any search text.
 * The caller still cancels the previous read and rejects superseded results.
 */
internal class SearchCadence {
    private var lastEdit = -1L

    fun waitMillis(query: String, now: Long): Long {
        if (query.isBlank()) {
            reset()
            return 0
        }
        val prior = lastEdit
        lastEdit = now
        return if (prior >= 0L && now >= prior && now - prior < 90L) 36L else 0L
    }

    fun reset() {
        lastEdit = -1L
    }
}

/** Keep the input bound without manufacturing an unpaired surrogate. */
internal fun String.boundedSearch(): String {
    val limit = 1024
    if (length <= limit) return this
    val end = if (this[limit - 1].isHighSurrogate() && this[limit].isLowSurrogate()) limit - 1 else limit
    return substring(0, end)
}
