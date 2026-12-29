package com.wangfind.android.storage

import android.content.ContentValues
import android.content.Context
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Build
import android.provider.MediaStore
import android.provider.Settings
import java.io.File
import org.json.JSONArray
import org.json.JSONException

/** Preserve each removed rule's own cut-off until the subtree can be checked. */
internal class ReopenedScope private constructor(private val cutoffs: Map<String, Long>) {
    constructor(rules: List<String>, since: Long) : this(rules.associate { it.take(513) to since })

    val rules get() = cutoffs.keys.toList()
    val since = cutoffs.values.max()
    private val groups = cutoffs.keys.groupBy { cutoffs.getValue(it) }
    // A user edit accepts 100 patterns, but several edits can accumulate
    // while one directory is unreadable. Do not truncate the second list.
    private val filters = groups.flatMap { (time, rules) ->
        rules.chunked(100).map { time to IgnoreRules(it) }
    }

    fun plus(other: ReopenedScope): ReopenedScope {
        if (other === this) return this
        val combined = cutoffs.toMutableMap()
        for ((rule, time) in other.cutoffs) combined[rule] = maxOf(combined[rule] ?: 0L, time)
        // Keep the encoded checkpoint below a CursorWindow row even for
        // escaped 512-character patterns. If the gap spans hundreds of rules,
        // treat the next unknown listing as history rather than a download.
        if (combined.size > MAX_RULES) return ReopenedScope(listOf("*"), maxOf(since, other.since))
        return ReopenedScope(combined)
    }

    fun directoryCutoff(directory: File, root: String): Long = filters.maxOfOrNull { (time, mask) ->
        if (mask.excludesTree(directory, root)) time else 0L
    } ?: 0L

    fun historical(file: File, directoryCutoff: Long, added: Long): Boolean =
        (directoryCutoff > 0L && added <= directoryCutoff) ||
            filters.any { (time, mask) -> added <= time && mask.excludes(file) }

    fun encode(): String {
        val array = JSONArray()
        for ((time, names) in groups) array.put(time).put(JSONArray(names))
        return array.toString()
    }

    companion object {
        private const val MAX_RULES = 256

        fun parse(raw: String): ReopenedScope? {
            try {
                val data = JSONArray(raw)
                if (data.length() !in 2..MAX_RULES * 2 || data.length() % 2 != 0) return null
                val rules = linkedMapOf<String, Long>()
                for (i in 0 until data.length() step 2) {
                    val time = data.getLong(i)
                    val names = data.getJSONArray(i + 1)
                    if (time <= 0 || names.length() !in 1..MAX_RULES - rules.size) return null
                    for (j in 0 until names.length()) {
                        val rule = names.getString(j)
                        if (rule.length > 513 || rule in rules) return null
                        rules[rule] = time
                    }
                }
                return ReopenedScope(rules)
            } catch (_: JSONException) {
                return null
            }
        }
    }
}

/**
 * Disposable directory checkpoints. This DB does not own user files or their history.
 * Every newly discovered directory is recorded before the parent can become clean.
 * A partial enumeration never advances its checkpoint.
 */
internal class DirectoryBook(context: Context, name: String = "discovery.db") : SQLiteOpenHelper(
    context, name, null, 2, DatabaseErrorHandler { damaged ->
        if (damaged.isOpen) runCatching { damaged.close() }
        SQLiteDatabase.deleteDatabase(context.getDatabasePath(name))
    }
) {
    init {
        require(name.matches(Regex("""[a-zA-Z0-9_-]+\.db""")))
    }

    private val app = context.applicationContext

    /** A disconnected provider, a changed database or a reboot must defeat fast resume. */
    fun mediaEpoch(volume: Volume): String? {
        if (Build.VERSION.SDK_INT < 30 || volume.mediaName != "external_primary") return null
        return try {
            val boot = Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1)
            if (boot < 0) return null
            val version = MediaStore.getVersion(app, volume.mediaName)?.takeIf { it.isNotBlank() } ?: return null
            val generation = MediaStore.getGeneration(app, volume.mediaName)
            if (generation <= 0) null else "$boot:$generation:$version"
        } catch (_: RuntimeException) {
            null
        }
    }

    override fun onOpen(db: SQLiteDatabase) {
        // Optional side cache. Keep the existing v2 checkpoint layout and upgrade path.
        // Joining to a published checkpoint prevents reuse after interrupted enumeration.
        if (!db.isReadOnly) {
            db.execSQL("""CREATE TABLE IF NOT EXISTS hot_checks (
                path TEXT PRIMARY KEY, checked INTEGER NOT NULL, elapsed INTEGER NOT NULL,
                proof TEXT NOT NULL, children INTEGER NOT NULL
            )""")
            // A nanosecond ctime/mtime and inode proof disqualifies a restored
            // directory timestamp without forcing every visit to enumerate files.
            db.execSQL("""CREATE TABLE IF NOT EXISTS directory_proofs (
                path TEXT PRIMARY KEY, checked INTEGER NOT NULL, proof TEXT NOT NULL
            )""")
        }
    }

    fun rememberHot(dir: File, checked: Long, elapsed: Long, proof: String, children: Int) {
        writableDatabase.execSQL(
            "INSERT OR REPLACE INTO hot_checks(path,checked,elapsed,proof,children) VALUES(?,?,?,?,?)",
            arrayOf(dir.path, checked, elapsed, proof, children)
        )
    }

    fun invalidateHot(dir: File) {
        writableDatabase.delete("hot_checks", "path=?", arrayOf(dir.path))
    }

    /** Count the actual child checkpoints, so a dropped child forces a real listing. */
    fun hotChildren(root: String, dir: File, stamp: Long, elapsed: Long, proof: String): List<File>? {
        if (stamp <= 0) return null
        val count = readableDatabase.rawQuery(
            """SELECT h.children FROM hot_checks h JOIN directories d ON d.path=h.path
                WHERE d.root=? AND d.path=? AND d.stamp=? AND d.checked=h.checked
                AND d.checked>0 AND d.staging=0 AND d.reopened IS NULL
                AND h.proof=? AND h.elapsed BETWEEN ? AND ?""",
            arrayOf(root, dir.path, stamp.toString(), proof, (elapsed - 120_000L).toString(), elapsed.toString())
        ).use { if (it.moveToFirst()) it.getInt(0) else return null }
        if (count !in 0..192) return null
        if (count == 0) return emptyList()
        val path = dir.path
        val children = readableDatabase.rawQuery(
            """SELECT path FROM directories WHERE root=? AND path>=? AND path<?
                AND instr(substr(path,length(?)+2),'/')=0 LIMIT 193""",
            arrayOf(root, "$path/", "${path}0", path)
        ).use { rows -> buildList { while (rows.moveToNext()) add(File(rows.getString(0))) } }
        return children.takeIf { it.size == count }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE directories (
            path TEXT PRIMARY KEY, root TEXT NOT NULL, stamp INTEGER NOT NULL DEFAULT 0,
            checked INTEGER NOT NULL DEFAULT 0, staging INTEGER NOT NULL DEFAULT 0
        )""")
        db.execSQL("CREATE INDEX roots ON directories(root, path)")
        addIncompleteScopes(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        check(oldVersion == 1 && newVersion == 2)
        addIncompleteScopes(db)
    }

    private fun addIncompleteScopes(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE directories ADD COLUMN reopened TEXT")
        db.execSQL("CREATE INDEX reopenings ON directories(root) WHERE reopened IS NOT NULL")
    }

    fun incompleteScopes(root: String): Map<String, ReopenedScope> {
        val scopes = HashMap<String, ReopenedScope>()
        return readableDatabase.rawQuery(
            "SELECT path,reopened FROM directories WHERE root=? AND reopened IS NOT NULL", arrayOf(root)
        ).use { cursor ->
            buildMap {
                while (cursor.moveToNext()) {
                    val raw = cursor.getString(1)
                    val scope = scopes[raw] ?: ReopenedScope.parse(raw)?.also { scopes[raw] = it } ?: continue
                    put(cursor.getString(0), scope)
                }
            }
        }
    }

    fun reset(root: String) {
        writableDatabase.delete("directory_proofs", "path=? OR (path>=? AND path<?)",
            arrayOf(root, "$root/", "${root}0"))
        writableDatabase.delete("hot_checks", "path>=? AND path<?", arrayOf("$root/", "${root}0"))
        writableDatabase.delete("directories", "root = ?", arrayOf(root))
    }

    fun track(
        root: String, paths: List<File>, deferred: Set<String> = emptySet(),
        includeStaged: Boolean = false, deferredTrees: List<File> = emptyList()
    ) {
        if (paths.isEmpty()) return
        transaction { db ->
            db.compileStatement("INSERT OR IGNORE INTO directories(path,root) VALUES(?,?)").use { insert ->
                insert.bindString(2, root)
                for (file in paths) {
                    insert.bindString(1, file.path)
                    insert.executeInsert()
                }
            }
            // Only invalidate the check time. A local edit during first indexing
            // can also supersede a staged listing. Keep scope and staging evidence.
            if (deferred.isNotEmpty()) {
                val published = if (includeStaged) "" else " AND staging=0"
                db.compileStatement(
                    "UPDATE directories SET checked=0 WHERE root=? AND path=? AND checked>0$published"
                ).use { mark ->
                    mark.bindString(1, root)
                    for (path in deferred) {
                        mark.bindString(2, path)
                        mark.executeUpdateDelete()
                    }
                }
            }
            if (deferredTrees.isNotEmpty()) {
                db.compileStatement(
                    "UPDATE directories SET checked=0 WHERE root=? AND path>=? AND path<? AND checked>0"
                ).use { mark ->
                    mark.bindString(1, root)
                    for (tree in deferredTrees) {
                        mark.bindString(2, tree.path + "/")
                        mark.bindString(3, tree.path + "0")
                        mark.executeUpdateDelete()
                    }
                }
            }
        }
    }

    /** Only a fully published, complete enumeration is a valid browsing snapshot. */
    fun current(root: String, dir: File, stamp: Long): Boolean {
        if (stamp <= 0L) return false
        return try {
            readableDatabase.rawQuery(
                "SELECT 1 FROM directories WHERE root=? AND path=? AND stamp=? AND checked>0 AND staging=0",
                arrayOf(root, dir.path, stamp.toString())
            ).use { it.moveToFirst() }
        } catch (_: android.database.sqlite.SQLiteException) {
            // Discovery checkpoints are disposable. A failing lookup must not hide files.
            false
        }
    }

    /** Check direct children in one SQLite query per scan chunk. */
    fun changed(root: String, children: List<File>, notBefore: Long = 0L): Set<String> {
        if (children.isEmpty()) return emptySet()
        require(children.size <= 256)
        val dirty = children.associateBy { it.path }.toMutableMap()
        val parameters = dirty.keys.joinToString(",") { "?" }
        readableDatabase.rawQuery(
            "SELECT path,stamp FROM directories WHERE root=? AND checked>? AND stamp>0 " +
                "AND path IN ($parameters)", (listOf(root, notBefore.toString()) + dirty.keys).toTypedArray()
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val path = cursor.getString(0)
                if (dirty[path]?.lastModified() == cursor.getLong(1)) dirty.remove(path)
            }
        }
        return dirty.keys
    }

    data class Checkpoint(val path: String, val stamp: Long, val checked: Long, val staged: Boolean,
        val proof: String? = null)

    fun page(root: String, after: String): List<Checkpoint> = readPage(readableDatabase, root, after)

    /**
     * The proof side table was added without changing the v2 directory schema.
     * SQLiteOpenHelper may return a read-only legacy database (e.g. storage
     * pressure); onOpen cannot create the optional table then. Read its existing
     * scoped checkpoints conservatively, with no proof, without swallowing
     * permission, corruption or other SQL failures.
     */
    internal fun readPage(db: SQLiteDatabase, root: String, after: String): List<Checkpoint> {
        val result = ArrayList<Checkpoint>(256)
        val proofTableAvailable = !db.isReadOnly || db.rawQuery(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name='directory_proofs'", null
        ).use { it.moveToFirst() }
        val sql = if (proofTableAvailable) {
            """SELECT d.path,d.stamp,d.checked,d.staging,p.proof FROM directories d
                LEFT JOIN directory_proofs p ON d.path=p.path AND d.checked=p.checked AND d.staging=0
                WHERE d.root=? AND d.path>? ORDER BY d.path LIMIT 256"""
        } else {
            """SELECT path,stamp,checked,staging,NULL FROM directories
                WHERE root=? AND path>? ORDER BY path LIMIT 256"""
        }
        db.rawQuery(sql, arrayOf(root, after)).use { c ->
            while (c.moveToNext()) result.add(Checkpoint(c.getString(0), c.getLong(1), c.getLong(2),
                c.getLong(3) != 0L, c.getString(4)))
        }
        return result
    }

    fun forget(path: String) {
        writableDatabase.delete("directory_proofs", "path=? OR (path>=? AND path<?)",
            arrayOf(path, "$path/", "${path}0"))
        writableDatabase.delete("hot_checks", "path=? OR (path>=? AND path<?)", arrayOf(path, "$path/", "${path}0"))
        writableDatabase.delete("directories", "path=? OR (path>=? AND path<?)", arrayOf(path, "$path/", "${path}0"))
    }

    fun stage(
        root: String, file: File, stamp: Long, time: Long, batch: Long, reopened: ReopenedScope? = null,
        proof: String? = null
    ) {
        val row = ContentValues().apply {
            put("path", file.path)
            put("root", root)
            put("stamp", stamp)
            put("checked", time)
            put("staging", batch)
            if (reopened != null) put("reopened", reopened.encode())
        }
        transaction { db ->
            // Neither an old proof nor a new staged proof can certify a cancelled
            // listing. The page query joins only a fully committed checkpoint.
            db.delete("directory_proofs", "path=?", arrayOf(file.path))
            check(db.insertWithOnConflict("directories", null, row, SQLiteDatabase.CONFLICT_REPLACE) > 0L)
            if (time > 0L && proof != null) db.execSQL(
                "INSERT INTO directory_proofs(path,checked,proof) VALUES(?,?,?)",
                arrayOf(file.path, time, proof)
            )
        }
    }

    fun invalidateInterrupted(root: String) {
        writableDatabase.execSQL("UPDATE directories SET checked=0, staging=0 WHERE root=? AND staging<>0", arrayOf(root))
    }

    /** A stopped confirmation can leave a deep directory dirty while its ancestors stay clean. */
    fun unconfirmed(root: String): List<File> = readableDatabase.rawQuery(
        "SELECT path FROM directories WHERE root=? AND checked=0 AND staging=0 ORDER BY path LIMIT 160",
        arrayOf(root)
    ).use { rows -> buildList { while (rows.moveToNext()) add(File(rows.getString(0))) } }

    fun commit(root: String, batch: Long) {
        // Only now did all descendants have a chance to take over any remaining
        // work. Cancellation after the parent was staged must leave its scope intact.
        writableDatabase.execSQL(
            "UPDATE directories SET staging=0, reopened=CASE WHEN stamp>0 THEN NULL ELSE reopened END " +
                "WHERE root=? AND staging=?", arrayOf(root, batch)
        )
    }

    private inline fun transaction(block: (SQLiteDatabase) -> Unit) {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            block(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
}
