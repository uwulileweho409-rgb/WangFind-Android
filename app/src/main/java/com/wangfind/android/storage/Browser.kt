package com.wangfind.android.storage

import android.database.sqlite.SQLiteException
import android.system.ErrnoException
import android.system.OsConstants
import com.wangfind.android.index.FileIndex
import com.wangfind.android.model.DirectoryTarget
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Direct browsing works during a first index, including user-excluded search folders. */
internal class Browser(
    private val index: FileIndex,
    private val book: DirectoryBook? = null,
    private val options: UserOptions? = null,
    private val readFacts: (File) -> Facts? = Boundaries::stat
) {
    /**
     * Always enumerate the authorized directory for a visible Files page. Neither a
     * committed directory timestamp nor an intact cached slice proves membership:
     * a writer can restore mtime, create a new child or change an earlier page.
     * Keep the legacy parameter for caller compatibility; display reads are live.
     */
    @Suppress("UNUSED_PARAMETER")
    suspend fun displayPage(
        dir: File, roots: List<Volume>, sort: Sort, showHidden: Boolean, limit: Int, offset: Int,
        forceLive: Boolean = false, onDirectory: ((DirectoryTarget?) -> Unit)? = null
    ): List<Entry> = withContext(Dispatchers.IO) {
        val volume = roots.filter { Boundaries.within(dir.path, it.root) }.minByOrNull { it.root.length }
            ?: throw SecurityException()
        Boundaries.checked(dir, roots)
        if (!dir.canRead() || !dir.isDirectory) throw IOException("目录不可用")
        livePage(dir, roots, volume, sort, showHidden, limit, offset, optionalMetadata = true,
            onDirectory = onDirectory)
    }

    /** Legacy indexed-page contract for index clients and checkpoint diagnostics.
     * Do not call this from a UI surface that lists the actual directory. */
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

        return livePage(dir, roots, volume, sort, showHidden, limit, offset, optionalMetadata = false)
    }

    /**
     * Read exactly one directory, including unindexed and search-excluded children.
     * Retain only the requested ordered prefix and small metadata batches; never
     * recurse or write to the index. The page's physical facts come from lstat.
     */
    private suspend fun livePage(
        dir: File, roots: List<Volume>, volume: Volume, sort: Sort, showHidden: Boolean,
        limit: Int, offset: Int, optionalMetadata: Boolean, onDirectory: ((DirectoryTarget?) -> Unit)? = null
    ): List<Entry> {
        if (limit <= 0) return emptyList()
        val before = readFacts(dir) ?: throw IOException("目录不可用")
        if (!before.directory) throw IOException("目录不可用")
        val target = if (onDirectory != null) Boundaries.directoryTarget(dir, volume, before) else null
        val take = limit.coerceAtMost(if (optionalMetadata) MAX_DISPLAY_PAGE else 2000)
        val skip = offset.coerceAtLeast(0)
        val order = rowOrder(sort, stableNativeOrder = optionalMetadata)
        val top = PriorityQueue<Entry>(order.reversed())
        val topPaths = HashSet<String>()
        val max = (take.toLong() + skip).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val context = currentCoroutineContext()
        val batch = ArrayList<Entry>(256)
        val rules = SourceRules.snapshot()
        val appLabels = FileFacts.visibleAppLabelsSnapshot()
        val registryReady = SourceRules.registryReadable()
        // Files navigation sorts on native facts on every page. In particular,
        // native NEWEST means descending filesystem modification time: availability
        // of advisory MediaStore/index addition dates must not change membership,
        // ordering, or page boundaries. Legacy index clients still use event time.
        val decorateBeforeSort = !optionalMetadata
        var metadataBudgetNanos = 40_000_000L
        suspend fun details(paths: List<String>): Map<String, Entry> {
            if (!optionalMetadata) return metadata(paths)
            if (metadataBudgetNanos <= 0) return emptyMap()
            val start = System.nanoTime()
            return try {
                // Optional decoration cannot initialize a cold database or wait for
                // its rebuild. Limit even a warm advisory query across the whole page.
                withTimeoutOrNull((metadataBudgetNanos / 1_000_000L).coerceAtLeast(1L)) {
                    index.lookupForBrowse(paths)
                }.orEmpty()
            } catch (_: SQLiteException) {
                emptyMap()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: IllegalStateException) {
                emptyMap()
            } finally {
                metadataBudgetNanos -= (System.nanoTime() - start).coerceAtLeast(0L)
            }
        }
        fun retain(row: Entry) {
            if (row.path in topPaths) return
            if (top.size < max || order.compare(row, top.peek()) < 0) {
                top.add(row)
                topPaths.add(row.path)
                if (top.size > max) topPaths.remove(top.remove().path)
            }
        }
        suspend fun flush() {
            if (batch.isEmpty()) return
            context.ensureActive()
            val hints = details(batch.map { it.path })
            for (raw in batch) retain(reconcileLive(raw, hints[raw.path], strict = optionalMetadata))
            batch.clear()
        }
        Files.newDirectoryStream(dir.toPath()).use { stream ->
            for (path in stream) {
                context.ensureActive()
                val file = path.toFile()
                if (file.parentFile != dir || Boundaries.skipChild(volume, file) ||
                    !showHidden && file.name.startsWith('.')) continue
                val stat = try {
                    readFacts(file)
                } catch (error: ErrnoException) {
                    // A child can vanish or be individually unreadable between readdir
                    // and lstat. A volume/IO error is not an empty directory.
                    if (optionalMetadata && error.errno != OsConstants.ENOENT &&
                        error.errno != OsConstants.EACCES && error.errno != OsConstants.EPERM) {
                        throw IOException("无法读取目录项目", error)
                    }
                    null
                } ?: continue
                val row = FileFacts.entry(file, volume.root, stat.directory, stat.bytes,
                    stat.modified, stat.identity, 0, rules = rules, appLabels = appLabels,
                    registryReady = registryReady)
                if (decorateBeforeSort) {
                    batch.add(row)
                    if (batch.size == 256) flush()
                } else retain(row)
            }
            flush()
        }
        context.ensureActive()
        val selected = top.sortedWith(order).drop(skip)
        val result = if (decorateBeforeSort || selected.isEmpty()) selected else {
            val hints = details(selected.map { it.path })
            selected.map { reconcileLive(it, hints[it.path], strict = true) }
        }
        // An offline volume, a replaced parent directory or a switched-in symlink
        // must not turn an in-flight listing into a successful empty/foreign page.
        Boundaries.checked(dir, roots)
        val after = readFacts(dir) ?: throw IOException("目录不可用")
        if (!after.directory || !dir.canRead() ||
            before.identity.isNotBlank() && after.identity != before.identity) throw StaleEntry()
        context.ensureActive()
        if (onDirectory != null) {
            if (target != Boundaries.directoryTarget(dir, volume, after)) throw StaleEntry()
            onDirectory(target)
        }
        return result
    }

    private suspend fun metadata(paths: List<String>): Map<String, Entry> = try {
        index.lookup(paths)
    } catch (_: SQLiteException) {
        emptyMap()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: IllegalStateException) {
        emptyMap()
    }

    private suspend fun optionalMetadata(paths: List<String>): Map<String, Entry> = try {
        withTimeoutOrNull(40L) { index.lookupForBrowse(paths) }.orEmpty()
    } catch (_: SQLiteException) {
        emptyMap()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: IllegalStateException) {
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

    private fun rowOrder(sort: Sort, stableNativeOrder: Boolean = false): Comparator<Entry> {
        // SQLite row IDs may appear/change during an index rebuild. Native pages
        // keep deterministic path/name tie breakers as metadata becomes available.
        val names = compareBy<Entry, String>(String.CASE_INSENSITIVE_ORDER) { it.name }
        val byName = if (stableNativeOrder) names.thenBy { it.name }.thenBy { it.path }
            else names.thenBy { it.id }
        fun descending(value: (Entry) -> Long): Comparator<Entry> {
            val primary = compareByDescending(value)
            return if (stableNativeOrder) primary.then(byName) else primary.thenByDescending { it.id }
        }
        return compareByDescending<Entry> { it.dir }.then(when (sort) {
            Sort.NAME -> byName
            Sort.TYPE -> compareBy<Entry> { it.kind }.thenBy { it.ext }.then(byName)
            Sort.SIZE -> descending { it.size }
            Sort.MODIFIED -> descending { it.modified }
            Sort.NEWEST -> descending { if (stableNativeOrder) it.modified else it.eventTime }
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
        val order = sort?.let { rowOrder(it, stableNativeOrder = true) }
        val best = order?.let { PriorityQueue<Entry>(it.reversed()) }
        val results = mutableListOf<Entry>()
        var skipped = 0
        val context = currentCoroutineContext()
        val candidates = paths.asSequence().distinct().filter { path ->
            context.ensureActive()
            val root = roots.firstOrNull { Boundaries.within(path, it.root) }
            root != null && (showHidden || !FileFacts.hidden(path.removePrefix(root.root)))
        }
        for (path in candidates) {
            context.ensureActive()
            val root = roots.firstOrNull { Boundaries.within(path, it.root) } ?: continue
            val row = savedEntry(path, roots, root) ?: continue
            if (best == null) {
                if (skipped < skip) skipped++ else results.add(row)
                if (results.size == limit) break
            } else if (best.size < max || order.compare(row, best.peek()) < 0) {
                best.add(row)
                if (best.size > max) best.poll()
            }
        }
        // As for Files, decorations cannot affect native page order or offsets.
        val selected = if (best == null) results else best.sortedWith(order).drop(skip)
        if (selected.isEmpty()) return selected
        val hints = optionalMetadata(selected.map { it.path })
        context.ensureActive()
        return selected.map { reconcileLive(it, hints[it.path], strict = true) }
    }

    private fun savedEntry(path: String, roots: List<Volume>, root: Volume): Entry? {
        return try {
            val file = Boundaries.checked(File(path), roots)
            val attrs = readFacts(file) ?: return null
            FileFacts.entry(file, root.root, attrs.directory, attrs.bytes, attrs.modified, attrs.identity, 0)
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        } catch (_: android.system.ErrnoException) {
            null
        }
    }

    companion object {
        /** 2,000 selectable rows plus an overflow sentinel for one complete native read. */
        internal const val MAX_DISPLAY_PAGE = 2001

        /** Bytes can change on the same inode while the writer still holds a pending row. */
        internal fun reconcileLive(raw: Entry, previous: Entry?, strict: Boolean = false): Entry {
            if (previous == null || previous.path != raw.path || previous.dir != raw.dir ||
                previous.identity != raw.identity || previous.root != raw.root) return raw
            if (strict && raw.identity.isBlank()) {
                // No verifiable physical identity means a reused path is ambiguous.
                // Do not inherit an old source, MIME or timestamp. A known pending
                // observation remains a conservative veto until independent checks.
                return if (!raw.dir && previous.pending) raw.copy(pending = true) else raw
            }
            if (previous.modified == raw.modified && (previous.size == raw.size || !strict && raw.dir)) {
                if (!strict) return if (raw.pending && !previous.pending) previous.copy(pending = true) else previous
                // Even matching metadata can only decorate a native row. Keep all
                // actual file facts, including its name, root, kind of object and size.
                // Unknown filename extensions can benefit from a validated media
                // type on the exact same physical version. Never replace a
                // specific native MIME with contradictory stored metadata.
                val mime = if (!raw.dir && raw.mime == "application/octet-stream")
                    FileFacts.mime(raw.name, previous.mime) else raw.mime
                return raw.copy(
                    mime = mime,
                    source = previous.source, evidence = previous.evidence,
                    confidence = previous.confidence, added = previous.added,
                    seen = previous.seen, confirmed = previous.confirmed,
                    baseline = previous.baseline, baselineTime = previous.baselineTime,
                    id = previous.id,
                    hidden = raw.hidden || previous.hidden,
                    pending = raw.pending || previous.pending
                )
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
                identity = if (row.metadataMissing || !row.receiptPairIntact) "lost" else row.id,
                trashPayload = row.payloadBinding
            )
        }

        /** Validate the selected object again before a queued action or URI grant. */
        fun verified(
            entry: Entry, roots: List<Volume>, unchanged: Boolean = true,
            snapshots: MutableMap<File, BasicFileAttributes>? = null
        ): File {
            if (entry.pending || entry.incompatible) throw StaleEntry("文件仍在写入或暂不可用")
            val file = File(entry.path)
            val attrs = Boundaries.checkedAttributes(file, roots, allowRoot = false)
            val facts = Boundaries.stat(file) ?: throw IOException("项目类型已变化")
            if (entry.dir != facts.directory ||
                entry.identity.isNotBlank() && entry.identity != facts.identity ||
                unchanged && !entry.dir && (entry.size != facts.bytes || entry.modified != facts.modified)) {
                throw StaleEntry("文件已被替换或修改，请重新选择")
            }
            if (snapshots != null) {
                val key = attrs.fileKey() ?: throw StaleEntry("无法确认原文件身份，请重新选择")
                if (entry.identity.isBlank() && entry.readKey != null && entry.readKey.physical != key)
                    throw StaleEntry("选中的文件已被替换，请重新选择")
                snapshots[file] = attrs
            }
            return file
        }
    }
}

class StaleEntry(reason: String = "项目状态已变化或暂不可用，请核对后重新选择") : IOException(reason)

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
