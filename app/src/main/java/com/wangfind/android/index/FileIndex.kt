package com.wangfind.android.index

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.os.CancellationSignal
import com.wangfind.android.model.Entry
import com.wangfind.android.model.MatchHints
import com.wangfind.android.model.Sort
import com.wangfind.android.storage.FileFacts
import com.wangfind.android.storage.SourceRule
import com.wangfind.android.storage.SourceRules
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
import kotlinx.coroutines.withTimeoutOrNull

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
    // Directory browsing can decorate native rows with metadata only when the
    // normal index owner has already opened a usable database. Never initiate
    // open, recovery, or migration for this optional lookup.
    @Volatile private var openedIndex: SQLiteDatabase? = null
    @Volatile private var closed = false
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

    /** A reusable listing covers only this level. Mutations must still veto on the whole subtree. */
    internal fun hasPendingDirectChild(directory: String): Boolean {
        require(isCleanPath(directory))
        return database.readableDatabase.rawQuery(
            "SELECT 1 FROM files WHERE parent=? AND pending<>0 LIMIT 1", arrayOf(directory)
        ).use { it.moveToFirst() }
    }

    internal fun hasWaitingChild(directory: String, signal: CancellationSignal? = null): Boolean {
        require(isCleanPath(directory))
        // Slash and '0' are consecutive code points under SQLite BINARY ordering.
        val sql = "SELECT 1 FROM files WHERE path>=? AND path<? AND pending<>0 LIMIT 1"
        return database.readableDatabase.rawQuery(sql, arrayOf("$directory/", "${directory}0"), signal).use {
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
        val db = database.readableDatabase
        if (!closed) openedIndex = db
        block(db, access, signal)
    }

    private suspend fun <T> write(block: IndexWriter.() -> T): T = withContext(Dispatchers.IO) {
        writes.withLock {
            val access = grants
            val db = database.writableDatabase
            if (!closed) openedIndex = db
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
        batch: Long, entries: List<Entry>, evidence: Map<String, LifecycleEvidence>,
        registryReady: Boolean = SourceRules.registryReadable(),
        sourceRules: List<SourceRule> = SourceRules.snapshot(),
        appLabels: Map<String, String> = FileFacts.visibleAppLabelsSnapshot()
    ) {
        for (start in entries.indices step 256) {
            val chunk = entries.subList(start, minOf(entries.size, start + 256))
            write { save(batch, chunk, evidence, registryReady, sourceRules, appLabels) }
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
        write { moved(oldPath, newPath, newRoot); Unit }

    internal suspend fun relocateCommitted(entry: Entry, newPath: String, newRoot: String): Boolean =
        write { moved(entry.path, newPath, newRoot, entry) }

    suspend fun forget(path: String) = write { removed(path) }

    /**
     * Notify the index of an already committed physical operation. An old UI
     * selection is not a license to erase a same-path replacement. Unknown
     * identity or a changed row must be reconciled by authorized enumeration.
     * The caller supplies POSITIVE authorized absence (not exists()==false).
     * It runs after obtaining the writer permit, immediately before deletion;
     * no newer scan can have committed a replacement in this transaction.
     * The callback must not query the index. Reconcile the real parent anyway.
     * Directory descendants are intentionally left to reconciliation.
     */
    internal suspend fun forgetCommitted(entry: Entry, stillAbsent: () -> Boolean): Boolean =
        write { removedIfUnchanged(entry, stillAbsent) }

    /** Only for a completed parent scan. Never erase the occupant at the exact path. */
    internal suspend fun forgetDescendants(path: String, root: String, stillReplacedOrMissing: () -> Boolean) =
        write { removeDescendants(path, root, stillReplacedOrMissing) }

    suspend fun reset(root: String) = write { resetVolume(root) }

    suspend fun lookup(paths: List<String>): Map<String, Entry> = read { db, access, signal ->
        db.lookupPaths(paths, access, signal)
    }

    /** Optional metadata only: never initialize/rebuild the index for a native listing. */
    internal suspend fun lookupForBrowse(
        paths: List<String>, budgetMillis: Long = 25
    ): Map<String, Entry> {
        currentCoroutineContext().ensureActive()
        val db = openedIndex?.takeIf { it.isOpen } ?: return emptyMap()
        if (closed || paths.isEmpty() || writes.isLocked || grants.roots.isEmpty()) return emptyMap()
        // This budget covers IO dispatch, SQLite connection contention and query
        // execution. QueryAccess links coroutine cancellation to native SQLite.
        // withTimeoutOrNull only handles this budget, never parent cancellation.
        return withTimeoutOrNull(budgetMillis) {
            queries.read { access, signal ->
                if (closed || openedIndex !== db || !db.isOpen || writes.isLocked) return@read emptyMap()
                try {
                    val rows = db.lookupPaths(paths, access, signal)
                    if (closed || openedIndex !== db || !db.isOpen) emptyMap() else rows
                } catch (_: SQLiteException) {
                    signal.throwIfCanceled()
                    emptyMap()
                } catch (_: IllegalStateException) {
                    // The owning helper may close or replace this handle concurrently.
                    signal.throwIfCanceled()
                    emptyMap()
                }
            }
        } ?: emptyMap()
    }

    suspend fun get(path: String): Entry? = lookup(listOf(path))[path]

    /** Filter options include only ready, visible files from authorized volumes. */
    internal suspend fun sourceLabels(): List<String> = read { db, access, signal ->
        if (access.roots.isEmpty()) return@read emptyList()
        db.rawQuery(
            "SELECT DISTINCT source FROM files WHERE ${access.sql} AND dir=0 AND pending=0 AND hidden=0 " +
                "AND source<>'' LIMIT 256",
            access.roots.toTypedArray(), signal
        ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
            .sortedWith(compareBy<String>({ fold(it) }, { it }))
    }

    /** Bound the menu, use arguments for user input, and never include revoked or pending files. */
    internal suspend fun extensionLabels(prefix: String = "", includeHidden: Boolean = false): List<String> =
        read { db, access, signal ->
            if (access.roots.isEmpty()) return@read emptyList()
            val needle = fold(prefix.trim().trimStart('.'))
            val visibility = if (includeHidden) "" else " AND hidden=0"
            val matching = if (needle.isEmpty()) "" else " AND instr(ext,?)=1"
            val args = if (needle.isEmpty()) access.roots else access.roots + needle
            db.rawQuery(
                "SELECT DISTINCT ext FROM files WHERE ${access.sql} AND dir=0 AND pending=0" +
                    visibility + " AND ext<>''" + matching + " LIMIT 128",
                args.toTypedArray(), signal
            ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }.sorted()
        }

    /** Metadata-only pass; leave identities, timestamps, visibility, pending flags, history and FTS unchanged. */
    internal suspend fun reclassifySources(
        root: String, rules: List<SourceRule>, appLabels: Map<String, String>, stillGranted: () -> Boolean
    ): Long {
        require(root in grants.roots)
        var after = 0L
        var changed = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            if (!stillGranted()) throw SecurityException()
            val page = write { reclassifySourcePage(root, after, rules, appLabels, stillGranted) }
            if (page.first == after) break
            after = page.first
            changed += page.second
        }
        return changed
    }

    /**
     * Single-volume candidates for the system picker. A provider can start the process before
     * any UI grants are installed. Its caller resolves and rechecks the opaque root separately.
     * Keep display names literal (including quotes and "ext:") and use our normal pinyin key.
     * Seek by row ID so rejecting a page of stale or wrong-type rows never repeats earlier pages.
     */
    internal fun searchDocuments(
        root: String, name: String, minSize: Long, modifiedSince: Long,
        beforeId: Long?, limit: Int, signal: CancellationSignal
    ): List<Entry> {
        signal.throwIfCanceled()
        require(isCleanPath(root))
        if (name.length > 1024 || '/' in name || '\u0000' in name) return emptyList()
        val db = database.readableDatabase
        val where = mutableListOf("root=?", "dir=0", "hidden=0", "pending=0", "stale=0", "identity<>''")
        val args = mutableListOf(root)
        if (beforeId != null) {
            where += "id<?"
            args += beforeId.toString()
        }
        if (minSize >= 0) {
            where += "size>=?"
            args += minSize.toString()
        }
        if (modifiedSince >= 0) {
            where += "modified>=?"
            args += modifiedSince.toString()
        }
        if (name.isNotEmpty()) {
            val needle = fold(name)
            where += "instr(search_key,?)>0"
            args += needle
            val grams = Grams.plan(needle, false)
            // The main search likewise avoids relying on potentially stale numeric postings.
            if (database.fts && !grams.numericSelection && grams.terms.isNotEmpty()) {
                where += "id IN (SELECT docid FROM grams WHERE grams MATCH ?)"
                args += grams.terms.take(16).joinToString(" ")
            }
        }
        return db.rows(where.joinToString(" AND "), args, "id DESC", limit, 0, signal)
    }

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
            // by_ext is ordered by event time. For dense extension searches by
            // name it can otherwise sort every match just to return 72 rows.
            val nameExtension = sort == Sort.NAME && plan.hints.any { it.field == MatchField.EXTENSION }
            if (orderIndex != null && (useFts || nameExtension) && needed <= MAX_PREFIX) {
                // A complete page in a prefix of this exact total order is necessarily
                // the same page as in the whole set. A short page proves nothing.
                val window = (needed * 6L).coerceIn(512L, MAX_PREFIX.toLong())
                val hits = db.rows(
                    "files.id=head.hit AND $verify", listOf(window.toString()) + args,
                    sort.sql, pageSize, offset, signal, sort.orderedPrefix()
                )
                if (hits.size == pageSize) return@read hits
                if (hits.isEmpty() && plan.numericGrams && plan.clauses.size == 1 &&
                    !inbox && sort == Sort.NEWEST && offset == 0 && from == 0L &&
                    until == Long.MAX_VALUE && kind.isBlank() && source.isBlank()) {
                    // No hit in the ordered head. For a sparse serial, walking
                    // by_event can cost a table seek per row. Read metadata in
                    // table order, retaining the exact filter and bounded SQL sort.
                    // The prefix only chooses the access path, never membership.
                    signal.throwIfCanceled()
                    return@read db.rows(verify, args, sort.sql, pageSize, 0, signal, "files NOT INDEXED")
                }
                if (!inbox && !plan.numericGrams && sort == Sort.NEWEST && offset == 0 && pageSize == RankedSearch.PAGE &&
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
        // A complete ordered prefix above is conclusive because it checks files
        // directly. Even a full MATCH page can omit an earlier stale digit posting,
        // shifting the next offset. Use the same exact predicate at every offset
        // for these queries, without first materialising a redundant MATCH page.
        val match = useFts && !plan.numericGrams
        val where = if (match) "$verify AND id IN (SELECT docid FROM grams WHERE grams MATCH ?)" else verify
        val bindings = if (match) args + plan.match else args
        // A first scan can contain future mtimes or newer MediaStore dates than a
        // newly discovered document. Group before LIMIT on the default Home feed only.
        val home = inbox && sort == Sort.NEWEST && query.isEmpty() && from == 0L &&
            until == Long.MAX_VALUE && kind.isBlank() && source.isBlank()
        val order = if (home) "baseline ASC,${sort.sql}" else sort.sql
        if (plan.pendingOnly) db.pendingPage(where, bindings, order, limit, offset, signal)
        else db.rows(where, bindings, order, limit, offset, signal)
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
        closed = true
        queries.replace(emptyList(), force = true)
        rankedRows = null
        openedIndex = null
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
