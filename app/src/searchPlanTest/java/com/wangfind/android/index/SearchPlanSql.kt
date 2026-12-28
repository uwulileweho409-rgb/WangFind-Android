package com.wangfind.android.index

internal enum class SearchPlanVariant(val tag: String) {
    RECENT("plan"), GUARDED("guard"), STRICT("strict"), STREAM("stream"), RANKED("ranked");

    val guarded get() = this != RECENT
    val checksPostings get() = this == STRICT || this == STREAM || this == RANKED
}

/** Shared only by JVM and instrumented tests. The base SQL still comes from FileIndex. */
internal object SearchPlanSql {
    const val FULL_FTS = "id IN (SELECT docid FROM grams WHERE grams MATCH ?)"
    private const val WINDOW = 12_288
    const val CUTOFF = "(SELECT max(id)-$WINDOW FROM files)"
    // The default sort is event_time DESC, id DESC. On ties, an excluded ID loses.
    private const val OLDER =
        "FROM files INDEXED BY by_event WHERE id<=$CUTOFF ORDER BY event_time DESC,id DESC"
    private const val RECENT =
        "id IN (SELECT docid FROM grams WHERE grams MATCH ? AND docid>$CUTOFF) AND " +
            "event_time>=COALESCE((SELECT event_time $OLDER LIMIT 1),-9223372036854775808)"
    // Also verify the 32 newest old IDs. The 33rd bounds all remaining rows there.
    private const val GUARDED =
        "id IN (SELECT docid FROM grams WHERE grams MATCH ? AND docid>$CUTOFF " +
            "UNION ALL SELECT older_id FROM (SELECT id AS older_id $OLDER LIMIT 32)) AND " +
            "event_time>=COALESCE((SELECT event_time $OLDER LIMIT 1 OFFSET 32),-9223372036854775808)"
    // Apply MATCH once to both regions. This trades the docid lower bound
    // within FTS4 for a single pass over postings, with the same rank guard.
    private const val STREAM =
        "id IN (SELECT docid FROM grams WHERE grams MATCH ? AND " +
            "(docid>$CUTOFF OR docid IN (SELECT id $OLDER LIMIT 32))) AND " +
            "event_time>=COALESCE((SELECT event_time $OLDER LIMIT 1 OFFSET 32),-9223372036854775808)"
    // Keep every old ID in the actual time prefix, including large batches of edits.
    // The cutoff only compresses the ID set. Newer IDs outside the prefix can pass
    // the time floor only on a tie, in which case they outrank any omitted old ID.
    private const val RANK_ORDER = "FROM files INDEXED BY by_event ORDER BY event_time DESC,id DESC"
    private const val RANKED =
        "id IN (SELECT docid FROM grams WHERE grams MATCH ? AND " +
            "(docid>$CUTOFF OR docid IN (SELECT id FROM (SELECT id $RANK_ORDER LIMIT $WINDOW) " +
            "WHERE id<=$CUTOFF))) AND event_time>=COALESCE(" +
            "(SELECT event_time $RANK_ORDER LIMIT 1 OFFSET ${WINDOW - 1}),-9223372036854775808)"

    fun candidate(original: String, variant: SearchPlanVariant, matchIndex: Int): String {
        check(FULL_FTS in original && "FROM files WHERE" in original)
        check(matchIndex > 0)
        // Full fallback requires a matching FTS posting even if search_key matches.
        // Reuse the original MATCH binding. Two range bounds give FTS4 a tighter
        // docid constraint on versions where equality with MATCH scans postings.
        val filter = when (variant) {
            SearchPlanVariant.RECENT -> RECENT
            SearchPlanVariant.GUARDED -> GUARDED
            SearchPlanVariant.STRICT -> GUARDED +
                " AND (id>$CUTOFF OR EXISTS(SELECT 1 FROM grams WHERE grams MATCH ?$matchIndex " +
                "AND docid>=files.id AND docid<=files.id))"
            SearchPlanVariant.STREAM -> STREAM
            SearchPlanVariant.RANKED -> RANKED
        }
        return original.replace("FROM files WHERE", "FROM files NOT INDEXED WHERE")
            .replace(FULL_FTS, filter)
    }

    // A prediction only. A complete page and the bound in the SQL above are still mandatory.
    fun eligible(count: Int, first: Long, last: Long, decreasing: Boolean, guarded: Boolean): Boolean =
        count in 4..72 && decreasing && first - last <= 2048L && (!guarded || first - last >= 256L)
}
