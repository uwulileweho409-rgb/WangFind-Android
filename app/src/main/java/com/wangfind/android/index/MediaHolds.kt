package com.wangfind.android.index

import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import com.wangfind.android.model.Entry
import java.security.MessageDigest
import java.util.Base64

/**
 * A veto, never a source of files. A positive MediaStore observation can outlive an
 * ignored subtree, a rebuild or a short-lived move hint. The caller must supply a
 * newly verified file. The table contains neither paths nor names to open.
 */
internal class MediaHolds(private val db: SQLiteDatabase, private val root: String) {
    private val sha by lazy(LazyThreadSafetyMode.NONE) { MessageDigest.getInstance("SHA-256") }
    private val volumeKey by lazy(LazyThreadSafetyMode.NONE) { digest(root) }

    private fun digest(value: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(sha.digest(value.toByteArray(Charsets.UTF_8)))

    internal data class Hold(
        val state: Int, val size: Long, val modified: Long, val baseline: Boolean,
        val seen: Long, val added: Long, val eventTime: Long
    ) {
        fun matches(row: Entry) = sameFingerprint(size, modified, added, row)

        // Empty path and id prevent restoration of an old path, row ID or source.
        fun previous(row: Entry) = row.copy(
            path = "", name = "", id = 0, pending = true, baseline = baseline,
            added = added, seen = seen, baselineTime = eventTime.takeIf { baseline }
        )
    }

    private fun present(signal: CancellationSignal?) = db.rawQuery(
        "SELECT 1 FROM media_holds WHERE volume_key=? LIMIT 1", arrayOf(volumeKey), signal
    ).use { it.moveToFirst() }

    /** Only probe newly encountered identities. Normal searches never consult this table. */
    fun lookup(candidates: Collection<Entry>): Map<String, Hold> =
        if (candidates.isEmpty() || !present(null)) emptyMap() else load(candidates, null)

    /** Direct folder use can precede indexing. Avoid a second stat when there are no retained flags. */
    fun vetoes(signal: CancellationSignal?, inspect: () -> List<Entry>): Map<String, LifecycleEvidence> {
        if (!present(signal)) return emptyMap()
        val rows = inspect()
        val held = load(rows, signal)
        return buildMap {
            for (row in rows) {
                val hold = held[row.identity] ?: continue
                if (row.root == root && row.path.startsWith(root + "/") && hold.matches(row)) {
                    put(row.path, LifecycleEvidence(hold.state and 4 != 0, PendingState.trashed(hold.state)))
                }
            }
        }
    }

    private fun load(candidates: Collection<Entry>, signal: CancellationSignal?): Map<String, Hold> {
        require(candidates.size <= 256)
        val keys = HashMap<String, String>()
        for (row in candidates) {
            signal?.throwIfCanceled()
            if (eligible(row)) keys[digest(row.identity)] = row.identity
        }
        if (keys.isEmpty()) return emptyMap()
        val found = HashMap<String, Hold>()
        db.rawQuery(
            "SELECT object_key,pending,size,modified,baseline,seen,added,event_time FROM media_holds " +
                "WHERE volume_key=? AND object_key IN (${marks(keys.size)})",
            (listOf(volumeKey) + keys.keys).toTypedArray(), signal
        ).use { c ->
            while (c.moveToNext()) {
                val identity = keys[c.getString(0)] ?: continue
                found[identity] = Hold(c.getInt(1), c.getLong(2), c.getLong(3), c.getInt(4) != 0,
                    c.getLong(5), c.getLong(6), c.getLong(7))
            }
        }
        return found
    }

    /** Same SQLite transaction as the current files row, including partial or explicit releases. */
    fun remember(row: Entry, state: Int) {
        if (!confirmed(state) || !eligible(row)) return
        db.execSQL(
            """INSERT OR REPLACE INTO media_holds
                (volume_key,object_key,size,modified,pending,baseline,seen,added,event_time)
                VALUES(?,?,?,?,?,?,?,?,?)""",
            arrayOf(volumeKey, digest(row.identity), row.size, row.modified, state,
                if (row.baseline) 1 else 0, row.seen, row.added, row.eventTime)
        )
    }

    fun release(identity: String) {
        if (identity.isBlank()) return
        db.delete("media_holds", "volume_key=? AND object_key=?", arrayOf(volumeKey, digest(identity)))
    }

    companion object {
        const val CONFIRMED = "pending IN (5,7,9,11,13,15)"
        fun confirmed(code: Int) = code in 5..15 && code and 1 == 1

        // Boundaries.stat supplies a device/inode identity only for a regular single-link
        // object. Never fall back to its name. An inode alone may have been reused.
        private fun eligible(row: Entry) = !row.dir && row.identity.isNotBlank() &&
            row.identity.length <= 128 && '/' !in row.identity && row.modified > 0 && row.size >= 0

        fun sameFingerprint(size: Long, modified: Long, added: Long, row: Entry) =
            eligible(row) && row.size == size && row.modified == modified &&
                (added <= 0 || row.added <= 0 || row.added == added)

        /** v1/v2 only stored a boolean. v3 has a partial index over confirmed lifecycle rows. */
        fun migrate(db: SQLiteDatabase) {
            val volumes = HashMap<String, MediaHolds>()
            fun importRows(sql: String) {
                db.rawQuery(sql, null).use { c ->
                    while (c.moveToNext()) {
                        val root = c.getString(0)
                        val row = Entry(
                            "", "", root = root, identity = c.getString(1), size = c.getLong(2),
                            modified = c.getLong(3), baseline = c.getInt(5) != 0, seen = c.getLong(6),
                            added = c.getLong(7), baselineTime = c.getLong(8)
                        )
                        volumes.getOrPut(root) { MediaHolds(db, root) }.remember(row, c.getInt(4))
                    }
                }
            }
            val fields = "root,identity,size,modified,pending,baseline,seen,added,"
            importRows("SELECT " + fields + "COALESCE(baseline_time,modified) FROM recent_moves m " +
                "WHERE dir=0 AND $CONFIRMED AND NOT EXISTS (" +
                "SELECT 1 FROM files f WHERE f.root=m.root AND f.identity<>'' AND f.identity=m.identity)")
            importRows("SELECT " + fields + "event_time FROM files " +
                "WHERE pending>=4 AND $CONFIRMED AND dir=0 LIMIT 8192")
        }
    }
}
