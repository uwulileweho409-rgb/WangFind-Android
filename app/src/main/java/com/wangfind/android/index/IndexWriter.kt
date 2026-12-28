package com.wangfind.android.index

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteStatement
import com.wangfind.android.model.Entry
import com.wangfind.android.storage.FileFacts
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.util.Locale
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive

internal fun isCleanPath(path: String) = path.length > 1 && path.startsWith('/') &&
    !path.endsWith('/') && '\u0000' !in path && "//" !in path &&
    "/../" !in path && "/./" !in path && !path.endsWith("/..") && !path.endsWith("/.")

private fun Boolean.number() = if (this) 1L else 0L

internal data class Scan(val root: String, val whole: Boolean, val ready: Boolean)

/** The writer owns a single short SQLite transaction; no UI callbacks run inside it. */
internal class IndexWriter(
    private val db: SQLiteDatabase,
    private val access: Grants,
    private val fts: Boolean,
    private val job: Job,
    private val dictionary: () -> Pinyin
) {
    // Counting changes to files excludes the FTS trigger's own row operations.
    var rowDelta = 0L
        private set

    private fun deleteFiles(where: String, vararg args: String) {
        rowDelta -= db.delete("files", where, args)
    }

    fun start(root: String, full: Boolean): Long {
        require(root in access.roots)
        db.execSQL("INSERT OR IGNORE INTO volumes(root) VALUES(?)", arrayOf(root))
        // Supersede an interrupted scan without throwing away its successfully indexed rows.
        db.execSQL("UPDATE files SET stale=0 WHERE root=? AND stale<>0", arrayOf(root))
        db.execSQL("DELETE FROM scans WHERE root=?", arrayOf(root))
        val now = System.currentTimeMillis()
        db.execSQL(
            "DELETE FROM recent_moves WHERE expires<=? OR expires>?",
            arrayOf(now, now + MOVE_WINDOW)
        )
        return db.compileStatement("INSERT INTO scans(root,whole) VALUES(?,?)").use {
            it.bindString(1, root)
            it.bindLong(2, full.number())
            it.executeInsert()
        }
    }

    private fun scan(id: Long): Scan? {
        return db.rawQuery(
            "SELECT s.root,s.whole,v.ready FROM scans s JOIN volumes v ON v.root=s.root WHERE s.id=?",
            arrayOf(id.toString())
        ).use { c ->
            if (!c.moveToFirst()) return@use null
            Scan(c.getString(0), c.getInt(1) == 1, c.getInt(2) == 1)
        }
    }

    private fun current(id: Long): Scan = checkNotNull(scan(id)) { "该扫描已被新任务替换" }
        .also { check(it.root in access.roots) { "存储卷授权已失效" } }

    fun listed(batch: Long, path: String): Boolean {
        val s = current(batch)
        require(isCleanPath(path) && (path == s.root || path.startsWith(s.root + "/")))
        // Mark now but unlink from the index only after successful scan completion.
        // A following upsert clears this flag, including for a move between two parents.
        return db.compileStatement(
            "UPDATE files SET stale=? WHERE parent=? AND root=? AND stamp<>?"
        ).use {
            it.bindLong(1, batch)
            it.bindString(2, path)
            it.bindString(3, s.root)
            it.bindLong(4, batch)
            it.executeUpdateDelete() > 0
        }
    }

    fun excluded(batch: Long, paths: List<String>) {
        val scan = current(batch)
        require(paths.size in 1..256)
        require(paths.all { isCleanPath(it) && it.startsWith(scan.root + "/") })
        db.execSQL("UPDATE files SET stale=? WHERE root=? AND path IN (${marks(paths.size)})",
            (listOf(batch, scan.root) + paths).toTypedArray())
    }

    fun complete(batch: Long, success: Boolean) {
        val s = scan(batch) ?: return
        if (success && s.root in access.roots) {
            job.ensureActive()
            // Keep a short, path-free hint for unpaired MOVED_FROM and MOVED_TO scans.
            // Ambiguous identities are deliberately excluded.
            db.execSQL(
                """INSERT OR REPLACE INTO recent_moves
                    (root,identity,old_id,size,modified,dir,pending,seen,added,baseline,expires,baseline_time)
                    SELECT root,identity,id,size,modified,dir,pending,seen,added,baseline,?,event_time
                    FROM files WHERE stale<>0 AND stale=? AND identity<>''
                    GROUP BY root,identity HAVING COUNT(*)=1 LIMIT 2048""",
                arrayOf(System.currentTimeMillis() + MOVE_WINDOW, batch)
            )
            db.execSQL(
                "DELETE FROM recent_moves WHERE old_id NOT IN " +
                    "(SELECT old_id FROM recent_moves ORDER BY expires DESC,old_id DESC LIMIT 4096)"
            )
            while (true) {
                val missing = db.rawQuery(
                    "SELECT path FROM files WHERE stale<>0 AND stale=? AND dir=1 LIMIT 64",
                    arrayOf(batch.toString())
                ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
                if (missing.isEmpty()) break
                for (path in missing) {
                    job.ensureActive()
                    dropSubtree(s.root, path)
                }
            }
            deleteFiles("stale<>0 AND stale=?", batch.toString())
            if (s.whole) db.execSQL("UPDATE volumes SET ready=1 WHERE root=?", arrayOf(s.root))
        } else {
            db.execSQL("UPDATE files SET stale=0 WHERE stale<>0 AND stale=?", arrayOf(batch))
        }
        db.execSQL("DELETE FROM scans WHERE id=?", arrayOf(batch))
    }

    fun save(batch: Long, entries: List<Entry>, evidence: Map<String, LifecycleEvidence> = emptyMap()) {
        val s = current(batch)
        require(entries.size <= 256)
        val paths = entries.mapTo(LinkedHashSet()) { row ->
            require(isCleanPath(row.path) && row.path.startsWith(s.root + "/"))
            require(row.root.isEmpty() || row.root == s.root)
            require(row.name == row.path.substringAfterLast('/'))
            row.path
        }
        val unique = if (entries.size == paths.size) entries else entries.associateBy { it.path }.values
        val pendingCodes = HashMap<Long, Int>()
        val old = db.lookupPaths(paths.toList(), access, pendingCodes = pendingCodes)
        val media = MediaHolds(db, s.root)
        val detached = media.lookup(unique.filter {
            !it.dir && it.identity.isNotBlank() && old[it.path]?.identity != it.identity
        })
        val candidateIds = unique.asSequence()
            .filter { it.path !in old && it.identity.isNotBlank() }.map { it.identity }.toSet()
        val moves = if (candidateIds.isNotEmpty() && s.ready) {
            moveHints(s.root, batch, candidateIds, paths, pendingCodes)
        } else {
            emptyMap()
        }
        val consumed = hashSetOf<Long>()
        val now = System.currentTimeMillis()
        withStatements { insert, update, touch, terms ->
            for (input in unique) {
                job.ensureActive()
                var previous = old[input.path]
                if (previous != null && (
                        previous.root != s.root || previous.dir != input.dir ||
                            (previous.identity.isNotBlank() && input.identity.isNotBlank() &&
                                previous.identity != input.identity)
                    )
                ) {
                    // A different object replaced this pathname.
                    dropSubtree(previous.root, input.path)
                    previous = null
                }
                if (previous == null) {
                    val hint = moves[input.identity]
                    if (hint != null && hint.id !in consumed &&
                        compatibleIdentity(hint, input) &&
                        (hint.path.isNotEmpty() || !MediaHolds.confirmed(pendingCodes[hint.id] ?: 0) ||
                            MediaHolds.sameFingerprint(hint.size, hint.modified, hint.added, input)) &&
                        (hint.path.isEmpty() || gone(hint.path))
                    ) {
                        previous = hint
                        consumed.add(hint.id)
                        if (hint.path.isEmpty()) {
                            db.execSQL("DELETE FROM recent_moves WHERE old_id=?", arrayOf(hint.id))
                        }
                        if (hint.path.isNotEmpty() && hint.dir) {
                            moveDescendants(hint, input.path, s.root)
                        }
                    }
                }
                // The hint may have expired, or only the parent directory had a move hint.
                // Retained flags supply history to resolve(), never override fresh evidence.
                val hold = if (previous == null) detached[input.identity]?.takeIf { it.matches(input) } else null
                if (hold != null) previous = hold.previous(input)
                val before = hold?.state ?: previous?.let { pendingCodes[it.id] } ?: 0
                val state = PendingState.resolve(input, previous, before, evidence[input.path])
                val resolved = if (state == 0) input else input.copy(
                    pending = true, hidden = input.hidden || PendingState.trashed(state)
                )
                val entry = mergeEntry(resolved, previous, s, now, PendingState.preserveBaseline(before))
                val alreadyLive = previous != null && previous.path.isNotEmpty()
                if (alreadyLive && before == state && previous?.copy(confirmed = entry.confirmed) == entry) {
                    touch.bindLong(1, entry.confirmed)
                    touch.bindLong(2, batch)
                    touch.bindLong(3, entry.id)
                    check(touch.executeUpdateDelete() == 1)
                } else {
                    if (MediaHolds.confirmed(state)) {
                        // An inherited key alone cannot bind a fresh observation to a single object.
                        if (input.identity.isNotBlank()) media.remember(entry, state)
                    } else if (MediaHolds.confirmed(before) || input.identity in detached) {
                        media.release(input.identity)
                    }
                    val changedName = !alreadyLive || previous?.name != entry.name
                    writeRow(
                        entry, batch, alreadyLive, changedName, if (alreadyLive) update else insert, terms, state
                    )
                }
            }
        }
    }

    /**
     * A known inode/media ID alone is insufficient. Live hard links, ambiguous
     * matches, unreadable paths and changed fingerprints must not become moves.
     */
    private fun moveHints(
        root: String, batch: Long, identities: Set<String>, newPaths: Set<String>,
        pendingCodes: MutableMap<Long, Int>
    ): Map<String, Entry?> {
        val where = "root=? AND identity<>'' AND identity IN (${marks(identities.size)})"
        val args = listOf(root) + identities
        val found = HashMap<String, Entry?>()
        fun accept(row: Entry, code: Int) {
            if (row.pending) pendingCodes[row.id] = code
            found[row.identity] = if (row.identity in found || row.path in newPaths) null else row
        }
        db.rawQuery(
            "SELECT $COLUMNS FROM files WHERE $where AND stamp<>?",
            (args + batch.toString()).toTypedArray()
        ).use { c -> while (c.moveToNext()) accept(c.entry(), c.getInt(16)) }
        db.rawQuery(
            "SELECT identity,old_id,size,modified,dir,pending,seen,added,baseline,baseline_time FROM recent_moves " +
                "WHERE $where AND expires>?", (args + System.currentTimeMillis().toString()).toTypedArray()
        ).use { c ->
            while (c.moveToNext()) {
                accept(
                    Entry(
                        path = "", name = "", root = root, identity = c.getString(0), id = c.getLong(1),
                        size = c.getLong(2), modified = c.getLong(3), dir = c.getInt(4) != 0,
                        pending = c.getInt(5) != 0, seen = c.getLong(6), added = c.getLong(7),
                        baseline = c.getInt(8) != 0,
                        baselineTime = if (c.getInt(8) != 0 && !c.isNull(9)) c.getLong(9) else null
                    ),
                    c.getInt(5)
                )
            }
        }
        return found
    }

    private fun gone(path: String): Boolean = try {
        Files.notExists(Paths.get(path), LinkOption.NOFOLLOW_LINKS)
    } catch (_: SecurityException) {
        false
    }

    private inline fun withStatements(
        block: (SQLiteStatement, SQLiteStatement, SQLiteStatement, SQLiteStatement?) -> Unit
    ) {
        db.compileStatement(INSERT).use { insert ->
            db.compileStatement(UPDATE).use { update ->
                db.compileStatement("UPDATE files SET confirmed=?, stamp=?, stale=0 WHERE id=?").use { touch ->
                    val terms = if (fts) db.compileStatement("INSERT INTO grams(docid,tokens) VALUES(?,?)") else null
                    terms.use { block(insert, update, touch, it) }
                }
            }
        }
    }

    private fun writeRow(
        entry: Entry, batch: Long, update: Boolean, changedName: Boolean,
        statement: SQLiteStatement, terms: SQLiteStatement?, state: Int
    ) {
        val key = dictionary().key(entry.name)
        with(statement) {
            var i = 1
            bindString(i++, entry.path)
            bindString(i++, entry.path.substringBeforeLast('/'))
            bindString(i++, entry.root)
            bindString(i++, entry.name)
            bindLong(i++, entry.dir.number())
            bindLong(i++, entry.size)
            bindLong(i++, entry.modified)
            bindString(i++, entry.mime)
            bindString(i++, entry.ext)
            bindString(i++, entry.kind)
            bindString(i++, entry.source)
            bindString(i++, entry.evidence)
            bindLong(i++, entry.confidence.toLong())
            bindLong(i++, entry.added)
            bindLong(i++, entry.seen)
            bindLong(i++, entry.confirmed)
            bindString(i++, entry.identity)
            bindLong(i++, entry.hidden.number())
            bindLong(i++, state.toLong())
            bindLong(i++, entry.baseline.number())
            bindLong(i++, entry.eventTime)
            bindString(i++, key)
            bindLong(i++, batch)
            if (entry.id == 0L) bindNull(i) else bindLong(i, entry.id)
        }
        val id = if (update) {
            check(statement.executeUpdateDelete() == 1)
            entry.id
        } else {
            statement.executeInsert().also {
                check(it > 0)
                rowDelta++
            }
        }
        if (terms != null && changedName) {
            if (update) db.execSQL("DELETE FROM grams WHERE docid=?", arrayOf(id))
            terms.bindLong(1, id)
            terms.bindString(2, Grams.index(key))
            terms.execute()
        }
    }

    fun moved(oldPath: String, newPath: String, newRoot: String) {
        if (oldPath == newPath) return
        require(newRoot in access.roots && newPath.startsWith(newRoot + "/"))
        require(isCleanPath(oldPath) && isCleanPath(newPath))
        require(!newPath.startsWith(oldPath + "/") && !oldPath.startsWith(newPath + "/"))
        val codes = HashMap<Long, Int>()
        val old = db.lookupPaths(listOf(oldPath), access, pendingCodes = codes)[oldPath] ?: return
        dropSubtree(newRoot, newPath)
        if (old.dir) moveDescendants(old, newPath, newRoot)
        val name = newPath.substringAfterLast('/')
        val ext = if (old.dir) "" else FileFacts.extension(name)
        val mime = if (old.dir || old.ext == ext) old.mime else FileFacts.mime(name)
        val kind = if (old.dir || old.ext == ext) old.kind else FileFacts.kind(ext, mime)
        val relative = newPath.removePrefix(newRoot)
        val parent = relative.substringBeforeLast('/')
        val source = FileFacts.source(parent, null)
        val ownerKnown = old.root == newRoot && old.confidence >= 90
        val before = old.path.removePrefix(old.root)
        val hiddenByOtherRule = old.hidden && !FileFacts.hidden(before) &&
            !FileFacts.noisy(before.substringBeforeLast('/'))
        val moved = old.copy(
            path = newPath, name = name, root = newRoot, ext = ext, mime = mime, kind = kind,
            identity = if (old.root == newRoot) old.identity else "",
            hidden = hiddenByOtherRule || FileFacts.hidden(relative) || FileFacts.noisy(parent),
            pending = old.pending || (!old.dir && FileFacts.temporary(name)),
            source = if (ownerKnown) old.source else source.source,
            confidence = if (ownerKnown) old.confidence else source.confidence,
            evidence = if (ownerKnown) old.evidence else source.reason
        )
        val batch = db.rawQuery("SELECT id FROM scans WHERE root=?", arrayOf(newRoot)).use { c ->
            if (c.moveToFirst()) c.getLong(0) else 0L
        }
        withStatements { _, update, _, terms ->
            val state = PendingState.resolve(moved, old, codes[old.id] ?: 0, null)
            writeRow(moved, batch, true, old.name != name, update, terms, state)
        }
    }

    private fun moveDescendants(old: Entry, newPath: String, newRoot: String) {
        require(!newPath.startsWith(old.path + "/") && !old.path.startsWith(newPath + "/"))
        // A direct watch can enumerate the target before either parent. Keep those
        // newer observations where paths collide. Remove only the old index copies.
        // SQLite length() counts Unicode scalar values, unlike Kotlin UTF-16 length.
        db.execSQL(
            """UPDATE OR IGNORE files SET
                path=?||substr(path,length(?)+1), parent=?||substr(parent,length(?)+1),
                identity=CASE WHEN root=? THEN identity ELSE '' END, root=?,
                confidence=CASE WHEN root=? AND confidence>=90 THEN confidence ELSE 0 END,
                stale=0 WHERE root=? AND path>=? AND path<?""",
            arrayOf(
                newPath, old.path, newPath, old.path, newRoot, newRoot,
                newRoot, old.root, old.path + "/", old.path + "0"
            )
        )
        deleteFiles("root=? AND path>=? AND path<?", old.root, old.path + "/", old.path + "0")
        val previous = old.path.removePrefix(old.root)
        val wasHidden = FileFacts.hidden(previous) || FileFacts.noisy(previous)
        // Re-evaluate each distinct parent, not each file. Preserve strong MediaStore
        // attribution on the same volume and unrelated hidden flags on clear paths.
        fun reclassify(parent: String) {
            job.ensureActive()
            val relative = parent.removePrefix(newRoot)
            val hidden = FileFacts.hidden(relative) || FileFacts.noisy(relative)
            val attribution = FileFacts.source(relative, null)
            db.execSQL(
                """UPDATE files SET
                    hidden=CASE WHEN ?=1 OR substr(name,1,1)='.' OR (pending & 8)<>0
                        THEN 1 WHEN ?=1 THEN 0 ELSE hidden END,
                    source=CASE WHEN confidence>=90 THEN source ELSE ? END,
                    evidence=CASE WHEN confidence>=90 THEN evidence ELSE ? END,
                    confidence=CASE WHEN confidence>=90 THEN confidence ELSE ? END
                    WHERE parent=? AND root=?""",
                arrayOf(
                    hidden.number(), wasHidden.number(), attribution.source, attribution.reason,
                    attribution.confidence, parent, newRoot
                )
            )
        }
        reclassify(newPath)
        var last = newPath
        while (true) {
            val parents = db.rawQuery(
                "SELECT DISTINCT parent FROM files WHERE parent>=? AND parent<? AND parent>? " +
                    "AND root=? ORDER BY parent LIMIT 128",
                arrayOf(newPath + "/", newPath + "0", last, newRoot)
            ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
            if (parents.isEmpty()) break
            for (parent in parents) reclassify(parent)
            last = parents.last()
        }
    }

    private fun dropSubtree(root: String, path: String) {
        require(isCleanPath(path) && path.startsWith(root + "/"))
        // A binary prefix range keeps '_' and '%' literal and never matches siblings.
        deleteFiles("root=? AND (path=? OR (path>=? AND path<?))", root, path, path + "/", path + "0")
    }

    fun removed(path: String) {
        require(isCleanPath(path) && path !in access.roots)
        val root = access.roots.filter { path.startsWith(it + "/") }.maxByOrNull { it.length } ?: return
        dropSubtree(root, path)
    }

    fun resetVolume(root: String) {
        require(root in access.roots)
        db.execSQL("DELETE FROM scans WHERE root=?", arrayOf(root))
        db.execSQL("DELETE FROM recent_moves WHERE root=?", arrayOf(root))
        deleteFiles("root=?", root)
        db.execSQL("DELETE FROM volumes WHERE root=?", arrayOf(root))
    }

    fun rememberQuery(query: String) {
        db.execSQL("INSERT OR REPLACE INTO history(query) VALUES(?)", arrayOf(query))
        db.execSQL("DELETE FROM history WHERE id NOT IN (SELECT id FROM history ORDER BY id DESC LIMIT 20)")
    }

    fun eraseHistory() {
        db.execSQL("DELETE FROM history")
    }

    companion object {
        private const val MOVE_WINDOW = 2 * 60 * 1000L
        private const val FIELDS = "path,parent,root,name,dir,size,modified,mime,ext,kind,source,evidence," +
            "confidence,added,seen,confirmed,identity,hidden,pending,baseline,event_time,search_key,stamp"
        private val INSERT = "INSERT INTO files($FIELDS,id) VALUES (${marks(FIELDS.count { it == ',' } + 2)})"
        private val UPDATE = "UPDATE files SET " + FIELDS.split(',').joinToString(",") { "$it=?" } +
            ",stale=0 WHERE id=?"
    }
}

internal fun compatibleIdentity(old: Entry, input: Entry): Boolean =
    old.identity.isNotBlank() && old.identity == input.identity && old.dir == input.dir &&
        (old.pending || (old.size == input.size && old.modified == input.modified))

internal fun mergeEntry(
    input: Entry, old: Entry?, scan: Scan, now: Long, preserveBaseline: Boolean = false
): Entry {
    val completed = old?.pending == true && !input.pending && !preserveBaseline
    // An established identity wins over the first scan of a re-included scope.
    val baseline = !completed && (old?.baseline ?: (!scan.ready || input.baseline))
    val keepSource = old != null && old.path == input.path && old.confidence > input.confidence
    return input.copy(
        id = old?.id ?: 0L,
        root = scan.root,
        size = input.size.coerceAtLeast(0),
        ext = input.ext.lowercase(Locale.ROOT),
        added = old?.added?.takeIf { it > 0 } ?: input.added.coerceAtLeast(0),
        seen = old?.seen?.takeIf { it > 0 } ?: input.seen.takeIf { it > 0 } ?: now,
        confirmed = input.confirmed.takeIf { it > 0 } ?: now,
        baseline = baseline,
        baselineTime = if (baseline) old?.baselineTime ?: old?.eventTime ?: input.modified else null,
        identity = input.identity.ifBlank { old?.identity.orEmpty() },
        source = if (keepSource) checkNotNull(old).source else input.source,
        evidence = if (keepSource) checkNotNull(old).evidence else input.evidence,
        confidence = if (keepSource) checkNotNull(old).confidence else input.confidence
    )
}
