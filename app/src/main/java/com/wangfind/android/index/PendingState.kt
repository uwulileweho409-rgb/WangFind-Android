package com.wangfind.android.index

import com.wangfind.android.model.Entry

/** An absent MediaStore row or omitted column must never imply a published download. */
internal data class LifecycleEvidence(val writing: Boolean?, val trashed: Boolean?)

/**
 * Existing v1/v2 rows contain 0 (ready) or 1 (pending). Keep both interpretations.
 * Higher bits travel with the row and with the short-lived move hint. A previous
 * finished item can temporarily be unsettled during edits, moves or a trash restore.
 * Completing that observation must not make historical content look newly acquired.
 */
internal object PendingState {
    private const val WAITING = 1
    private const val KEEP_BASELINE = 2
    private const val WRITING = 4
    private const val TRASHED = 8
    // A first sighting after unignore is provisional until stability is confirmed.
    // A later positive MediaStore signal supersedes this bit, unlike KEEP_BASELINE
    // for edits of previously confirmed historical data.
    private const val REOPENING = 16
    private const val REOPENED_WAIT = REOPENING or WAITING

    // Also allow the one provisional waiting code. Exclude trash and any
    // unknown future state, even when a stale row's separate hidden flag was lost.
    const val SEARCHABLE = "(((pending>0 AND pending<$TRASHED AND (pending & $WAITING)=$WAITING) " +
        "OR pending=$REOPENED_WAIT) " +
        "AND dir=0 AND hidden=0)"

    fun preserveBaseline(code: Int) = code and KEEP_BASELINE != 0 || code == REOPENED_WAIT
    fun trashed(code: Int) = code and TRASHED != 0

    fun resolve(row: Entry, old: Entry?, before: Int, evidence: LifecycleEvidence?): Int {
        if (row.dir) return 0
        val writing = evidence?.writing ?: (before and WRITING != 0)
        val trash = evidence?.trashed ?: trashed(before)
        if (!row.pending && !writing && !trash) return 0
        if (!writing && !trash && (before == REOPENED_WAIT || (old == null && row.baseline))) {
            return REOPENED_WAIT
        }
        val preserve = before and KEEP_BASELINE != 0 || old?.pending == false ||
            trash || row.name.startsWith(".trashed-", ignoreCase = true)
        return WAITING or (if (preserve) KEEP_BASELINE else 0) or
            (if (writing) WRITING else 0) or (if (trash) TRASHED else 0)
    }
}
