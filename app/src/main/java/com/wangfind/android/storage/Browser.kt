package com.wangfind.android.storage

import android.database.sqlite.SQLiteException
import com.wangfind.android.index.FileIndex
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Sort
import com.wangfind.android.ops.TrashEntry
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.READ
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.Locale
import java.util.PriorityQueue
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Direct browsing works during a first index, including user-excluded search folders. */
internal class Browser(
    private val index: FileIndex,
    private val book: DirectoryBook? = null,
    private val options: UserOptions? = null
) {
    suspend fun page(
        dir: File, roots: List<Volume>, sort: Sort, showHidden: Boolean, limit: Int, offset: Int,
        forceLive: Boolean = false
    ): List<Entry> {
        val volume = roots.filter { Boundaries.within(dir.path, it.root) }.minByOrNull { it.root.length }
            ?: throw SecurityException()
        Boundaries.checked(dir, roots)
        if (!dir.canRead() || !dir.isDirectory) throw IOException("目录不可用")
        if (limit <= 0) return emptyList()
        val take = limit.coerceAtMost(2000)
        val skip = offset.coerceAtLeast(0)
        val stamp = dir.lastModified()
        // A complete volume can still contain stale, interrupted or intentionally partial
        // directories. Validate the checkpoint on both sides of the SQLite page query.
        try {
            if (!forceLive && book != null && coversChildren(dir, volume, showHidden) &&
                index.isReady(volume.root) && book.current(volume.root, dir, stamp)) {
                val cached = index.children(dir.path, sort, take, skip, showHidden)
                if (dir.lastModified() == stamp && book.current(volume.root, dir, stamp) &&
                    coversChildren(dir, volume, showHidden)) return cached
            }
        } catch (_: SQLiteException) {
            // A broken index must not prevent direct navigation.
        }

        val order = rowOrder(sort)
        val top = PriorityQueue<Entry>(order.reversed())
        val max = (take.toLong() + skip).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val context = currentCoroutineContext()
        val batch = ArrayList<Entry>(256)
        suspend fun flush() {
            if (batch.isEmpty()) return
            context.ensureActive()
            // Merge before selecting the page. A new download can retain an old mtime.
            // Bounded batches also keep the same tie breakers as cached pages.
            val details = metadata(batch.map { it.path })
            for (raw in batch) {
                val row = reconcileLive(raw, details[raw.path])
                if (top.size < max || order.compare(row, top.peek()) < 0) {
                    top.add(row)
                    if (top.size > max) top.poll()
                }
            }
            batch.clear()
        }
        Files.newDirectoryStream(dir.toPath()).use { stream ->
            for (path in stream) {
                context.ensureActive()
                val file = path.toFile()
                if (Boundaries.skipChild(volume, file) || !showHidden && file.name.startsWith('.')) continue
                val stat = try { Boundaries.stat(file) } catch (_: android.system.ErrnoException) { null } ?: continue
                batch.add(FileFacts.entry(file, volume.root, stat.directory, stat.bytes,
                    stat.modified, stat.identity, 0))
                if (batch.size == 256) flush()
            }
            flush()
        }
        context.ensureActive()
        return top.sortedWith(order).drop(skip)
    }

    private suspend fun metadata(paths: List<String>): Map<String, Entry> = try {
        index.lookup(paths)
    } catch (_: SQLiteException) {
        emptyMap()
    }

    /** Search exclusions must never hide children in a direct folder view. */
    private fun coversChildren(dir: File, volume: Volume, showHidden: Boolean): Boolean {
        val relative = dir.path.removePrefix(volume.root)
        if (!showHidden && (FileFacts.hidden(relative) || FileFacts.noisy(relative))) return false
        val rules = options?.ignored.orEmpty()
        // Changing a rule does not touch the directory mtime. A previous checkpoint
        // may omit newly visible children even when the user just cleared every rule.
        // An interrupted scan may also have indexed a temporary rule set.
        if (options != null && (options.indexedRules(volume.root) != rules ||
                options.ruleChangeInProgress(volume.root))) return false
        if (rules.isEmpty()) return true
        val path = dir.path.lowercase(Locale.ROOT)
        return rules.none { raw ->
            val rule = raw.trim().removeSuffix("/").take(512).lowercase(Locale.ROOT)
            !rule.startsWith('/') || '*' in rule || '?' in rule ||
                Boundaries.within(path, rule) || rule.substringBeforeLast('/') == path
        }
    }

    private fun rowOrder(sort: Sort): Comparator<Entry> {
        val byName = compareBy<Entry, String>(String.CASE_INSENSITIVE_ORDER) { it.name }.thenBy { it.id }
        return compareByDescending<Entry> { it.dir }.then(when (sort) {
            Sort.NAME -> byName
            Sort.TYPE -> compareBy<Entry> { it.kind }.thenBy { it.ext }.then(byName)
            Sort.SIZE -> compareByDescending<Entry> { it.size }.thenByDescending { it.id }
            Sort.MODIFIED -> compareByDescending<Entry> { it.modified }.thenByDescending { it.id }
            Sort.NEWEST -> compareByDescending<Entry> { it.eventTime }.thenByDescending { it.id }
        }).thenBy { it.name }.thenBy { it.path }
    }

    /**
     * A null order preserves the preference order: newest visit first for recents and
     * insertion order for favorites. Omit missing and hidden paths before counting offsets.
     * An explicit sort can span many folders, so use the full path as the final tie breaker.
     */
    suspend fun saved(
        paths: List<String>, roots: List<Volume>, showHidden: Boolean = true,
        limit: Int = Int.MAX_VALUE, offset: Int = 0, sort: Sort? = null
    ): List<Entry> {
        if (roots.isEmpty() || limit <= 0) return emptyList()
        val skip = offset.coerceAtLeast(0)
        val max = (skip.toLong() + limit).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val order = sort?.let(::rowOrder)
        val best = order?.let { PriorityQueue<Entry>(it.reversed()) }
        val results = mutableListOf<Entry>()
        var skipped = 0
        val context = currentCoroutineContext()
        val candidates = paths.asSequence().distinct().filter { path ->
            context.ensureActive()
            val root = roots.firstOrNull { Boundaries.within(path, it.root) }
            root != null && (showHidden || !FileFacts.hidden(path.removePrefix(root.root)))
        }
        for (batch in candidates.chunked(256)) {
            val indexed = metadata(batch)
            for (path in batch) {
                context.ensureActive()
                val root = roots.firstOrNull { Boundaries.within(path, it.root) } ?: continue
                val row = savedEntry(path, roots, root, indexed[path]) ?: continue
                if (best == null) {
                    if (skipped < skip) skipped++ else results.add(row)
                    if (results.size == limit) return results
                } else if (best.size < max || order.compare(row, best.peek()) < 0) {
                    best.add(row)
                    if (best.size > max) best.poll()
                }
            }
        }
        return if (best == null) results else best.sortedWith(order).drop(skip)
    }

    private fun savedEntry(path: String, roots: List<Volume>, root: Volume, indexed: Entry?): Entry? {
        return try {
            val file = Boundaries.checked(File(path), roots)
            val attrs = Boundaries.stat(file) ?: return null
            val raw = FileFacts.entry(file, root.root, attrs.directory, attrs.bytes, attrs.modified, attrs.identity, 0)
            reconcileLive(raw, indexed)
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        } catch (_: android.system.ErrnoException) {
            null
        }
    }

    companion object {
        /** Bytes can change on the same inode while the writer still holds a pending row. */
        internal fun reconcileLive(raw: Entry, previous: Entry?): Entry {
            if (previous == null || previous.path != raw.path || previous.dir != raw.dir ||
                previous.identity != raw.identity || previous.root != raw.root) return raw
            if (previous.modified == raw.modified && (raw.dir || previous.size == raw.size)) {
                return if (raw.pending && !previous.pending) previous.copy(pending = true) else previous
            }
            return if (!raw.dir && previous.pending) raw.copy(pending = true) else raw
        }

        fun trash(row: TrashEntry): Entry {
            val name = row.original.name
            val ext = FileFacts.extension(name)
            return Entry(
                row.id, name, dir = row.directory, size = row.size, ext = ext,
                mime = FileFacts.mime(name), kind = if (row.directory) "文件夹" else FileFacts.kind(ext),
                evidence = row.original.path, seen = row.trashedAt,
                identity = if (row.metadataMissing || !row.receiptPairIntact) "lost" else row.id
            )
        }

        /** Validate the selected object again before a queued action or URI grant. */
        fun verified(entry: Entry, roots: List<Volume>, unchanged: Boolean = true): File {
            if (entry.pending || entry.incompatible) throw StaleEntry()
            val file = Boundaries.checked(File(entry.path), roots, allowRoot = false)
            val facts = Boundaries.stat(file) ?: throw IOException("项目类型已变化")
            if (entry.dir != facts.directory ||
                entry.identity.isNotBlank() && entry.identity != facts.identity ||
                unchanged && !entry.dir && (entry.size != facts.bytes || entry.modified != facts.modified)) {
                throw StaleEntry()
            }
            return file
        }
    }
}

class StaleEntry : IOException("文件已变化，请刷新后重新选择")

/** Non-destructive, bounded analysis of the largest same-size candidates. */
internal suspend fun duplicates(index: FileIndex, roots: List<Volume>): List<Entry> {
    val groups = index.duplicateCandidates(2000).groupBy { it.size }
    val buffer = ByteArray(128 * 1024)
    val other = ByteArray(buffer.size)
    val context = currentCoroutineContext()
    val found = arrayListOf<Entry>()
    var number = 0
    for (candidates in groups.values) {
        if (candidates.size < 2) continue
        val digests = linkedMapOf<List<Byte>, MutableList<Entry>>()
        val physical = hashSetOf<Any>()
        for (entry in candidates) {
            context.ensureActive()
            try {
                val file = Browser.verified(entry, roots)
                // An additional hard link does not occupy another file's worth of space.
                // If neither source can identify this object, omit it from cleanup advice.
                val key = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                    .fileKey() ?: entry.identity.takeIf { it.isNotEmpty() } ?: continue
                if (key in physical) continue
                val digest = MessageDigest.getInstance("SHA-256")
                Files.newInputStream(file.toPath(), READ, NOFOLLOW_LINKS).buffered().use { input ->
                    while (true) {
                        context.ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        digest.update(buffer, 0, n)
                    }
                }
                Browser.verified(entry, roots)
                physical.add(key)
                digests.getOrPut(digest.digest().toList()) { arrayListOf() }.add(entry)
            } catch (_: IOException) {
                // Modified or unavailable candidates are never offered for cleanup.
            } catch (_: SecurityException) {
                // Revoked root or a symlink swapped into an indexed path.
            } catch (_: android.system.ErrnoException) {
                // Vanished while hashing.
            }
        }
        for (group in digests.values.filter { it.size > 1 }) {
            val reference = group.first()
            val equal = group.drop(1).filter { e ->
                context.ensureActive()
                try {
                    val a = Browser.verified(reference, roots)
                    val b = Browser.verified(e, roots)
                    Files.newInputStream(a.toPath(), READ, NOFOLLOW_LINKS).buffered().use { left ->
                        Files.newInputStream(b.toPath(), READ, NOFOLLOW_LINKS).buffered().use check@{ right ->
                            while (true) {
                                context.ensureActive()
                                val n = left.read(buffer)
                                if (n != right.read(other)) return@check false
                                if (n < 0) break
                                for (i in 0 until n) if (buffer[i] != other[i]) return@check false
                            }
                            Browser.verified(reference, roots)
                            Browser.verified(e, roots)
                            true
                        }
                    }
                } catch (_: IOException) {
                    false
                } catch (_: SecurityException) {
                    false
                } catch (_: android.system.ErrnoException) {
                    false
                }
            }
            if (equal.isNotEmpty()) {
                number++
                val label = "第 $number 组 · 共 ${equal.size + 1} 份"
                (listOf(reference) + equal).forEach { found.add(it.copy(evidence = label)) }
            }
        }
    }
    return found
}
