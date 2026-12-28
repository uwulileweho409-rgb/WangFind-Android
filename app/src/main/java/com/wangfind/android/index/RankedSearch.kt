package com.wangfind.android.index

import com.wangfind.android.model.Entry

/** A second, bounded first-page attempt after the usual 512-row prefix falls short. */
internal object RankedSearch {
    const val PAGE = 73
    // API 31 improved at 500k, while the 100k P95 regressed. Do not infer table
    // size from AUTOINCREMENT, which retains the high-water mark after deletes.
    const val MIN_ROWS = 500_000L
    fun largeEnough(rows: Long): Boolean = rows >= MIN_ROWS
    private const val WINDOW = 12_288
    private const val CUTOFF = "(SELECT max(id)-$WINDOW FROM files)"
    private const val ORDERED = "FROM files INDEXED BY by_event ORDER BY event_time DESC,id DESC"

    // Cover the whole time prefix. All high IDs pass the first check. Low IDs have to
    // occur in the prefix, so apply the ID filter *after* the ordered LIMIT.
    // A high ID from outside the prefix can pass the time floor only on a tie,
    // when it sorts before every omitted low ID. Keep MATCH mandatory for both.
    // All bounds and results are read by one statement. Never accept a short page.
    const val MATCH =
        "id IN (SELECT docid FROM grams WHERE grams MATCH ? AND " +
            "(docid>$CUTOFF OR docid IN (SELECT id FROM (SELECT id $ORDERED LIMIT $WINDOW) " +
            "WHERE id<=$CUTOFF))) AND event_time>=COALESCE(" +
            "(SELECT event_time $ORDERED LIMIT 1 OFFSET ${WINDOW - 1}),-9223372036854775808)"

    /** Cost prediction only. Clustered hits can be the entire contents of a new root. */
    fun likelyFull(hits: List<Entry>): Boolean {
        // At three hits per 512, the next 24 such groups would still not fill this page.
        if (hits.size !in 4 until PAGE || hits.first().id <= WINDOW) return false
        if (hits.first().id - hits.last().id !in 256L..2048L) return false
        for (i in 1 until hits.size) if (hits[i - 1].id <= hits[i].id) return false
        return true
    }
}
