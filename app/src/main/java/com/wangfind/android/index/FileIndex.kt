package com.wangfind.android.index

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import com.wangfind.android.model.Entry
import com.wangfind.android.model.MatchHints
import com.wangfind.android.model.Sort
import com.wangfind.android.storage.FileFacts
import java.io.Closeable
import java.util.PriorityQueue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class IndexStats(val count: Long, val bytes: Long, val kinds: Map<String, Long>)
data class FolderSize(val path: String, val bytes: Long, val count: Long)

internal const val COLUMNS = "path,name,dir,size,modified,mime,ext,kind,source,evidence,confidence," +
    "added,seen,confirmed,identity,hidden,pending,baseline,id,root,event_time"

internal fun Cursor.entry() = Entry(
    path = getString(0), name = getString(1), dir = getInt(2) != 0, size = getLong(3),
    modified = getLong(4), mime = getString(5), ext = getString(6), kind = getString(7),
    source = getString(8), evidence = getString(9), confidence = getInt(10),
    added = getLong(11), seen = getLong(12), confirmed = getLong(13), identity = getString(14),
    hidden = getInt(15) != 0, pending = getInt(16) != 0, baseline = getInt(17) != 0,
    id = getLong(18), root = getString(19),
    baselineTime = if (getInt(17) != 0) getLong(20) else null
)

internal class Grants(val roots: List<String>) {
    val sql = if (roots.isEmpty()) "0" else "root IN (${marks(roots.size)})"
}

internal fun SQLiteDatabase.lookupPaths(
    paths: List<String>,
    grants: Grants,
    signal: CancellationSignal? = null,
    pendingCodes: MutableMap<Long, Int>? = null
): Map<String, Entry> {
    if (grants.roots.isEmpty() || paths.isEmpty()) return emptyMap()
    val result = LinkedHashMap<String, Entry>()
    for (batch in paths.chunked(256)) {
        val q = "SELECT $COLUMNS FROM files WHERE ${grants.sql} AND path IN (${marks(batch.size)})"
        rawQuery(q, (grants.roots + batch).toTypedArray(), signal).use { c ->
            while (c.moveToNext()) {
                val row = c.entry()
                if (row.pending) pendingCodes?.put(row.id, c.getInt(16))
                result[row.path] = row
            }
        }
    }
    return result
}

/**
 * Index operations never open document contents. Use one instance per process. Roots
 * are deliberately empty on startup, until the storage layer checks current grants.
 */
class FileIndex internal constructor(
    context: Context,
    dbName: String,
    private val allowRanked: (Long) -> Boolean = RankedSearch::largeEnough
) : Closeable {
    constructor(context: Context) : this(context, "wangfind.db")

    private val app = context.applicationContext
    private val database = IndexDatabase(app, dbName)
    private val pinyin by lazy { Pinyin(app.assets.open("pinyin.txt").bufferedReader()) }
    private val writes = Mutex()
    // The process owns one writer. Unknown until the first eligible sparse page.
    // A corruption recovery can reopen the same helper without closing FileIndex.
    // Do not apply an old database's total or deltas to the replacement.
    private class RankedRows(val owner: SQLiteDatabase, @Volatile var count: Long)
    @Volatile private var rankedRows: RankedRows? = null
    private fun SQLiteDatabase.knownRows() = rankedRows?.takeIf { it.owner === this }
    private val queries = QueryAccess()
    private val grants get() = queries.current

    /**
     * Veto only. Providers may start the process before SyncEngine has installed its grants.
     * The caller checks storage boundaries separately. This never returns new paths or grants.
     * Called from IO or a DocumentsProvider binder thread, never during composition.
     */
    internal fun blockedPaths(paths: Collection<String>, signal: CancellationSignal? = null): Set<String> {
        if (paths.isEmpty()) return emptySet()
        val db = database.readableDatabase
        val result = HashSet<String>()
        for (batch in paths.chunked(192)) {
            signal?.throwIfCanceled()
            db.rawQuery("SELECT path FROM files WHERE pending<>0 AND path IN (${marks(batch.size)})",
                batch.toTypedArray(), signal).use { c ->
                while (c.moveToNext()) result.add(c.getString(0))
            }
        }
        return result
    }

    internal fun hasWaitingChild(directory: String): Boolean {
        require(isCleanPath(directory))
        // Slash and '0' are consecutive code points under SQLite BINARY ordering.
        val sql = "SELECT 1 FROM files WHERE path>=? AND path<? AND pending<>0 LIMIT 1"
        return database.readableDatabase.rawQuery(sql, arrayOf("$directory/", "${directory}0")).use {
            it.moveToFirst()
        }
    }

    /** Veto only, including on a cold provider start. Never returns an unknown path or grants access. */
    internal fun retainedMedia(
        root: String, signal: CancellationSignal, inspect: () -> List<Entry>
    ): Map<String, LifecycleEvidence> = MediaHolds(database.readableDatabase, root).vetoes(signal, inspect)

    suspend fun setRoots(roots: Set<String>) {
        val paths = roots.map { it.trimEnd('/') }.distinct().sorted()
        require(paths.size <= 128 && paths.all { isCleanPath(it) })
        queries.replace(paths)
    }

    /** Cancellation propagates to native SQLite even when a CursorWindow is filling. */
    private suspend fun <T> read(
        block: (SQLiteDatabase, Grants, CancellationSignal) -> T
    ): T = queries.read { access, signal ->
        block(database.readableDatabase, access, signal)
    }

    private suspend fun <T> write(block: IndexWriter.() -> T): T = withContext(Dispatchers.IO) {
        writes.withLock {
            val access = grants
            val db = database.writableDatabase
            val job = currentCoroutineContext().job
            val writer = IndexWriter(db, access, database.fts, job) { pinyin }
            db.beginTransactionNonExclusive()
            val result = try {
                job.ensureActive()
                val value = writer.block()
                job.ensureActive()
                if (grants !== access) throw CancellationException("存储授权已变化")
                db.setTransactionSuccessful()
                value
            } finally {
                db.endTransaction()
            }
            // Only publish changes after a successful commit, never on rollback.
            if (writer.rowDelta != 0L) db.knownRows()?.let { it.count += writer.rowDelta }
            result
        }
    }

    private fun SQLiteDatabase.canRank(signal: CancellationSignal): Boolean {
        knownRows()?.let { return allowRanked(it.count) }
        // Avoid queuing a search behind the scanner. A competing read or write
        // just takes the existing full query. No startup or per-query count.
        if (!writes.tryLock()) return false
        val count = try {
            knownRows()?.count ?: run {
                val rows = rawQuery("SELECT count(*) FROM files", null, signal).use {
                    check(it.moveToFirst())
                    it.getLong(0)
                }
                signal.throwIfCanceled()
                rankedRows = RankedRows(this, rows)
                rows
            }
        } finally {
            writes.unlock()
        }
        return allowRanked(count)
    }

    suspend fun isReady(root: String): Boolean = read { db, access, signal ->
        root in access.roots && db.rawQuery(
            "SELECT 1 FROM volumes WHERE root=? AND ready=1", arrayOf(root), signal
        ).use { it.moveToFirst() }
    }

    /** A separate checkpoint DB can outlive a rebuilt or damaged file index. */
    internal suspend fun canResume(root: String): Boolean = read { db, access, signal ->
        root in access.roots && db.rawQuery(
            "SELECT 1 FROM volumes WHERE root=? AND ready=0", arrayOf(root), signal
        ).use { it.moveToFirst() }
    }

    /** Lifecycle changes may leave both filesystem dates and MediaStore dates unchanged. */
    internal suspend fun awaitingMedia(root: String): List<String> = read { db, access, signal ->
        if (root !in access.roots) return@read emptyList()
        db.rawQuery(
            "SELECT parent FROM files WHERE root=? AND pending>=4 AND ${MediaHolds.CONFIRMED} " +
                "GROUP BY parent ORDER BY MIN(confirmed),parent LIMIT 32",
            arrayOf(root), signal
        ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
    }

    suspend fun begin(root: String, full: Boolean): Long = write { start(root, full) }

    suspend fun upsert(batch: Long, entries: List<Entry>) = upsertObserved(batch, entries, emptyMap())

    internal suspend fun upsertObserved(
        batch: Long, entries: List<Entry>, evidence: Map<String, LifecycleEvidence>
    ) {
        for (start in entries.indices step 256) {
            val chunk = entries.subList(start, minOf(entries.size, start + 256))
            write { save(batch, chunk, evidence) }
        }
    }

    /** Only after successful, complete enumeration and all direct child upserts. */
    suspend fun finishDirectory(batch: Long, path: String) {
        reconcileDirectory(batch, path)
    }

    /** True if the commit must still prune entries absent from this enumeration. */
    internal suspend fun reconcileDirectory(batch: Long, path: String): Boolean = write { listed(batch, path) }

    /** Explicit ignore matches need no inference from missing or unreadable siblings. */
    internal suspend fun reconcileExcluded(batch: Long, paths: List<String>) = write { excluded(batch, paths) }

    suspend fun finish(batch: Long, success: Boolean) = write { complete(batch, success) }

    /** These are index notifications, never filesystem operations. */
    suspend fun relocate(oldPath: String, newPath: String, newRoot: String) =
        write { moved(oldPath, newPath, newRoot) }

    suspend fun forget(path: String) = write { removed(path) }
    suspend fun reset(root: String) = write { resetVolume(root) }

    suspend fun lookup(paths: List<String>): Map<String, Entry> = read { db, access, signal ->
        db.lookupPaths(paths, access, signal)
    }

    suspend fun get(path: String): Entry? = lookup(listOf(path))[path]

    suspend fun search(
        query: String,
        sort: Sort,
        limit: Int,
        offset: Int = 0,
        inbox: Boolean = false,
        from: Long = 0,
        until: Long = Long.MAX_VALUE,
        kind: String = "",
        source: String = "",
        showHidden: Boolean = false,
        allowPending: Boolean = true
    ): List<Entry> = read { db, access, signal ->
        if (access.roots.isEmpty() || limit <= 0 || from >= until || '\u0000' in query) {
            return@read emptyList()
        }
        val plan = SearchQuery.parse(query)
        if (plan.pendingOnly && (inbox || !allowPending)) return@read emptyList()
        val status = if (plan.pendingOnly) PendingState.SEARCHABLE else "pending=0"
        val clauses = mutableListOf(access.sql, status)
        val args = access.roots.toMutableList()
        if (!plan.pendingOnly && (inbox || !showHidden)) clauses.add("hidden=0")
        if (inbox) {
            clauses.add("dir=0")
            // Installed apps can populate entire sets of bundled tones at first boot.
            // Keep them directly browsable and searchable without displacing downloads.
            // Android 12 also ships Gmail tones in subfolders. Match the complete
            // relative path for non-identical names (verified in the upgrade journey).
            // Never interpret user filenames as patterns or hide attachments by name.
            clauses.add(
                """(kind<>'音频' OR NOT (
                    (length(substr(parent,length(root)+1)) - length(replace(substr(parent,length(root)+1), '/', ''))=4 AND (
                    lower(substr(parent,length(root)+1)) GLOB '/android/media/*/notifications' OR
                    lower(substr(parent,length(root)+1)) GLOB '/android/media/*/ringtones' OR
                    lower(substr(parent,length(root)+1)) GLOB '/android/media/*/alarms')) OR
                    (length(name)>4 AND lower(substr(name,-4))='.ogg' AND (
                     lower(substr(parent,length(root)+1))=
                     '/android/media/com.google.android.gm/notifications/' || lower(substr(name,1,length(name)-4))
                     OR lower(substr(path,length(root)+1)) IN (
                       '/android/media/com.google.android.gm/notifications/shrink_ray/shrink ray.ogg',
                       '/android/media/com.google.android.gm/notifications/snap/snappy.ogg',
                       '/android/media/com.google.android.gm/notifications/music_box/music box.ogg'
                     )))
                ))"""
            )
        }
        if (from > 0) {
            clauses.add("event_time>=?")
            args.add(from.toString())
        }
        if (until < Long.MAX_VALUE) {
            clauses.add("event_time<?")
            args.add(until.toString())
        }
        if (kind.isNotBlank()) {
            clauses.add("kind=?")
            args.add(kind)
        }
        if (source.isNotBlank()) {
            clauses.add("source=?")
            args.add(source)
        }
        clauses.addAll(plan.clauses)
        args.addAll(plan.values)
        val verify = clauses.joinToString(" AND ")
        val useFts = database.fts && plan.match.isNotEmpty()
        val pageSize = limit.coerceAtMost(MAX_PAGE)
        val needed = offset.coerceAtLeast(0).toLong() + pageSize
        if (!plan.pendingOnly) {
            if (plan.sizePredicates.isNotEmpty() && db.smallSizeRange(plan.sizePredicates, signal)) {
                // A small size range is a complete superset, including for mixed keyword
                // queries. The original filters, requested ordering and pagination still apply.
                return@read db.rows(verify, args, sort.sql, pageSize, offset, signal,
                    "files INDEXED BY by_size")
            }
            val orderIndex = sort.orderIndex
            if (orderIndex != null && useFts && needed <= MAX_PREFIX) {
                // A complete page in a prefix of this exact total order is necessarily
                // the same page as in the whole set. A short page proves nothing.
                val window = (needed * 6L).coerceIn(512L, MAX_PREFIX.toLong())
                val hits = db.rows(
                    "files.id=head.hit AND $verify", listOf(window.toString()) + args,
                    sort.sql, pageSize, offset, signal, sort.orderedPrefix()
                )
                if (hits.size == pageSize) return@read hits
                if (!inbox && sort == Sort.NEWEST && offset == 0 && pageSize == RankedSearch.PAGE &&
                    RankedSearch.likelyFull(hits) && db.canRank(signal)) {
                    // Reapply every predicate to one candidate snapshot. A concurrent writer
                    // may have changed the rows since the prefix, so do not merge the pages.
                    signal.throwIfCanceled()
                    val ranked = db.rows(
                        "$verify AND ${RankedSearch.MATCH}", args + plan.match, sort.sql,
                        pageSize, offset, signal, "files NOT INDEXED", requireFullPage = true
                    )
                    if (ranked.size == pageSize) return@read ranked
                }
            } else if (orderIndex != null && (useFts || plan.sizePredicates.isNotEmpty()) &&
                db.densePrefix(sort, verify, args, signal)) {
                // This is an unbounded ordered scan with SQL LIMIT/OFFSET on matching
                // rows, never a slice of the sampled prefix. Sparse tails stay correct.
                return@read db.rows(verify, args, sort.sql, pageSize, offset, signal,
                    "files INDEXED BY $orderIndex")
            }
        }
        signal.throwIfCanceled()
        val where = if (useFts) {
            args.add(plan.match)
            "$verify AND id IN (SELECT docid FROM grams WHERE grams MATCH ?)"
        } else verify
        // A first scan can contain future mtimes or newer MediaStore dates than a
        // newly discovered document. Group before LIMIT on the default Home feed only.
        val home = inbox && sort == Sort.NEWEST && query.isEmpty() && from == 0L &&
            until == Long.MAX_VALUE && kind.isBlank() && source.isBlank()
        val order = if (home) "baseline ASC,${sort.sql}" else sort.sql
        if (plan.pendingOnly) db.pendingPage(where, args, order, limit, offset, signal)
        else db.rows(where, args, order, limit, offset, signal)
    }

    /**
     * Reuse the scanner's exact temporary-name and noise rules. Imported legacy rows may
     * have an empty extension, or a hidden flag from before a parent directory moved.
     * Filter before either offset or limit, keeping at most one output page in memory.
     */
    private fun SQLiteDatabase.pendingPage(
        where: String, args: List<String>, order: String, limit: Int, offset: Int, signal: CancellationSignal
    ): List<Entry> {
        val take = limit.coerceAtMost(MAX_PAGE)
        var skip = offset.coerceAtLeast(0)
        val query = "SELECT $COLUMNS FROM files WHERE $where ORDER BY $order"
        return rawQuery(query, args.toTypedArray(), signal).use { cursor ->
            val nameColumn = cursor.getColumnIndexOrThrow("name")
            val pathColumn = cursor.getColumnIndexOrThrow("path")
            val rootColumn = cursor.getColumnIndexOrThrow("root")
            buildList {
                while (size < take && cursor.moveToNext()) {
                    signal.throwIfCanceled()
                    val name = cursor.getString(nameColumn)
                    if (FileFacts.temporary(name)) continue
                    val path = cursor.getString(pathColumn)
                    val root = cursor.getString(rootColumn)
                    if (!path.startsWith("$root/") || !isCleanPath(path)) continue
                    val relative = path.substring(root.length + 1)
                    if (FileFacts.hidden(relative) || FileFacts.noisy(relative.substringBeforeLast('/', ""))) continue
                    if (skip > 0) {
                        skip--
                        continue
                    }
                    add(cursor.entry())
                }
            }
        }
    }

    /** Decorations for an already fetched page, never a second storage or index query. */
    suspend fun matchHints(query: String, entries: List<Entry>): Map<String, MatchHints> {
        val access = grants
        if (entries.isEmpty() || query.isBlank() || access.roots.isEmpty()) return emptyMap()
        // MainModel is already on IO. Stay on its worker instead of bouncing through
        // Default, IO, Default and IO again. A first dictionary load is still off main.
        val output = withContext(Dispatchers.IO) {
            val terms = SearchQuery.parse(query).hints
            if (terms.isEmpty()) return@withContext emptyMap<String, MatchHints>()
            val projection = MatchProjector(terms) { pinyin }
            val result = LinkedHashMap<String, MatchHints>(entries.size.coerceAtMost(MAX_PAGE))
            val context = currentCoroutineContext()
            for (entry in entries) {
                context.ensureActive()
                if (grants !== access) throw CancellationException("存储授权已变化")
                if (entry.root !in access.roots) continue
                val hint = projection.hints(entry)
                if (hint.nameRanges.isNotEmpty() || hint.pathRanges.isNotEmpty() || hint.reason.isNotEmpty()) {
                    result[entry.path] = hint
                }
            }
            result
        }
        if (grants !== access) throw CancellationException("存储授权已变化")
        return output
    }

    suspend fun children(
        path: String,
        sort: Sort,
        limit: Int,
        offset: Int = 0,
        showHidden: Boolean = false
    ): List<Entry> = read { db, access, signal ->
        val hidden = if (showHidden) "" else " AND hidden=0"
        db.rows(
            "${access.sql} AND parent=?$hidden", access.roots + path,
            "dir DESC,${sort.sql}", limit, offset, signal
        )
    }

    private fun SQLiteDatabase.rows(
        where: String, args: List<String>, order: String, limit: Int, offset: Int,
        signal: CancellationSignal, source: String = "files", requireFullPage: Boolean = false
    ): List<Entry> {
        if (limit <= 0) return emptyList()
        val q = "SELECT $COLUMNS FROM $source WHERE $where ORDER BY $order LIMIT ? OFFSET ?"
        val values = args + limit.coerceAtMost(MAX_PAGE).toString() + offset.coerceAtLeast(0).toString()
        return rawQuery(q, values.toTypedArray(), signal).use { cursor ->
            // Avoid decoding rejected candidates before the complete fallback.
            if (requireFullPage && cursor.count != limit) return@use emptyList()
            buildList {
                while (cursor.moveToNext()) {
                    signal.throwIfCanceled()
                    add(cursor.entry())
                }
            }
        }
    }

    suspend fun stats(): IndexStats = read { db, access, signal ->
        var count = 0L
        val bytes = linkedMapOf<String, Long>()
        val q = "SELECT kind,COUNT(*),TOTAL(size) FROM files WHERE ${access.sql} " +
            "AND dir=0 AND pending=0 AND hidden=0 GROUP BY kind ORDER BY TOTAL(size) DESC"
        db.rawQuery(q, access.roots.toTypedArray(), signal).use { c ->
            while (c.moveToNext()) {
                count += c.getLong(1)
                bytes[c.getString(0)] = c.getDouble(2).toLong()
            }
        }
        IndexStats(count, bytes.values.sum(), bytes)
    }

    /**
     * Stream direct folder totals in prefix order. A directory is complete when the
     * next path leaves its subtree. Only ancestors and the requested top N stay in RAM.
     */
    suspend fun largestFolders(limit: Int = 30): List<FolderSize> = read { db, access, signal ->
        if (limit < 1) return@read emptyList()
        val reducer = FolderReducer(limit.coerceAtMost(1000))
        val q = "SELECT root,parent,TOTAL(size),COUNT(*) FROM files WHERE ${access.sql} " +
            "AND dir=0 AND pending=0 AND hidden=0 GROUP BY root,parent ORDER BY root,parent||'/'"
        db.rawQuery(q, access.roots.toTypedArray(), signal).use { c ->
            while (c.moveToNext()) {
                signal.throwIfCanceled()
                reducer.add(c.getString(0), c.getString(1), c.getDouble(2).toLong(), c.getLong(3))
            }
        }
        reducer.results()
    }

    /** Same-size candidates only. Callers must compare actual contents before grouping. */
    suspend fun duplicateCandidates(limit: Int = 500): List<Entry> = read { db, access, signal ->
        val visible = "${access.sql} AND dir=0 AND hidden=0 AND pending=0 AND size>0"
        db.rows(
            "$visible AND size IN (SELECT size FROM files WHERE $visible GROUP BY size HAVING COUNT(*)>1)",
            access.roots + access.roots, Sort.SIZE.sql, limit, 0, signal
        )
    }

    suspend fun history(): List<String> = read { db, access, signal ->
        if (access.roots.isEmpty()) return@read emptyList()
        db.rawQuery("SELECT query FROM history ORDER BY id DESC LIMIT 20", null, signal).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }
    }

    suspend fun remember(query: String) {
        val clean = query.trim()
        if (clean.isNotEmpty() && clean.length <= 1024 && grants.roots.isNotEmpty()) {
            write { rememberQuery(clean) }
        }
    }

    suspend fun clearHistory() = write { eraseHistory() }

    suspend fun maintenance() = withContext(Dispatchers.IO) {
        writes.withLock {
            val db = database.writableDatabase
            db.rawQuery("PRAGMA optimize", null).use { it.moveToFirst() }
            db.rawQuery("PRAGMA wal_checkpoint(PASSIVE)", null).use { it.moveToFirst() }
            Unit
        }
    }

    override fun close() {
        queries.replace(emptyList(), force = true)
        rankedRows = null
        database.close()
    }

    private companion object {
        const val MAX_PAGE = 2000
        const val MAX_PREFIX = 4096
    }
}

internal class FolderReducer(private val limit: Int) {
    private val ordering = compareBy<FolderSize> { it.bytes }.thenByDescending { it.path }
    private val best = PriorityQueue<FolderSize>(ordering)
    private val stack = ArrayList<FolderSize>()
    private var volume = ""

    private fun pop() {
        val folder = stack.removeAt(stack.lastIndex)
        best.add(folder)
        if (best.size > limit) best.remove()
        if (stack.isNotEmpty()) {
            val parent = stack.last()
            stack[stack.lastIndex] = parent.copy(
                bytes = parent.bytes + folder.bytes, count = parent.count + folder.count
            )
        }
    }

    fun add(root: String, parent: String, total: Long, count: Long) {
        if (root != volume) {
            while (stack.isNotEmpty()) pop()
            volume = root
        }
        if (!parent.startsWith("$root/")) return
        while (stack.isNotEmpty() && !parent.startsWith(stack.last().path + "/")) pop()
        var length = stack.lastOrNull()?.path?.length ?: root.length
        while (length < parent.length) {
            val end = parent.indexOf('/', length + 1)
            length = if (end < 0) parent.length else end
            stack.add(FolderSize(parent.substring(0, length), 0, 0))
        }
        stack[stack.lastIndex] = FolderSize(parent, total, count)
    }

    fun results(): List<FolderSize> {
        while (stack.isNotEmpty()) pop()
        return best.sortedWith(ordering.reversed())
    }
}
