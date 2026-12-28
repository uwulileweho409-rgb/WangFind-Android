package com.wangfind.android.storage

import android.os.SystemClock
import android.system.ErrnoException
import com.wangfind.android.index.FileIndex
import com.wangfind.android.index.LifecycleEvidence
import com.wangfind.android.model.Progress
import java.io.File
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.ArrayDeque
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal enum class Scope { EVENTS, FOREGROUND, VERIFY, REFRESH, REBUILD }

internal data class Request(
    val scope: Scope = Scope.EVENTS,
    val directories: Set<File> = emptySet(),
    val closed: Set<String> = emptySet(),
    val media: Boolean = false,
    val confirmations: Int = 0,
    val invalidated: Set<String> = emptySet(),
    val refreshWatches: Boolean = false
)

internal val watchNames = listOf(
    "Download", "Downloads", "Documents", "Bluetooth", "Huawei/Browser/Download",
    "Tencent/QQfile_recv", "Tencent/MicroMsg/Download", "tencent/QQfile_recv",
    "tencent/MicroMsg/Download", "Android/media/com.tencent.mm",
    "Android/media/com.tencent.mm/MicroMsg/Download", "Android/media/com.tencent.mobileqq",
    "DCIM/Camera", "Pictures", "Pictures/WeiXin", "Download/WeChat", "Download/WeiXin",
    "Download/QQ", "Download/ChatGPT", "Download/Bluetooth"
)

internal data class ScanOutcome(
    val files: Long,
    val skipped: Int,
    val retry: Set<File>,
    val watched: Set<File>,
    val retryAt: Long
)

/**
 * The filesystem is the source of truth. Every directory has an independent completion
 * barrier. No missing-path inference is made from a failed read, a cancellation or an
 * offline volume. A scanner is invoked by one writer and does no main-thread work.
 */
internal class Scanner(
    private val index: FileIndex,
    private val book: DirectoryBook,
    private val catalog: MediaCatalog,
    private val options: UserOptions,
    private val readFacts: (File) -> Facts? = Boundaries::stat,
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
    private val stillGranted: () -> Boolean
) {
    private val stability = Stability()

    suspend fun scan(
        volumes: List<Volume>, request: Request, report: (Progress) -> Unit,
        changed: () -> Unit
    ): ScanOutcome {
        val rules = options.ignored
        val ignore = IgnoreRules(rules)
        val retry = linkedSetOf<File>()
        var retryAt = 0L
        var publicationAt = Long.MAX_VALUE
        val watches = linkedSetOf<File>()
        var count = 0L
        var skipped = 0
        var lastReport = 0L
        var lastRefresh = 0L
        val context = currentCoroutineContext()
        for (vol in volumes) {
            context.ensureActive()
            if (!stillGranted()) throw SecurityException()
            val root = vol.root
            if (request.scope == Scope.REBUILD) {
                index.reset(root)
                book.reset(root)
                options.setChecking(root, false)
            }
            val initial = !index.isReady(root)
            val verify = request.scope >= Scope.VERIFY || initial
            val applied = options.indexedRules(root)
            val scopeChanged = rules != applied
            val interrupted = options.ruleChangeInProgress(root)
            val start = System.currentTimeMillis()
            // The user may have edited the rules just before the process stopped,
            // or while this particular volume was offline. An unchanged mtime
            // does not prove that a formerly excluded child has been visited.
            val exhaustive = request.scope >= Scope.REFRESH ||
                (scopeChanged || interrupted) && request.scope >= Scope.FOREGROUND
            val removed = if (!initial && scopeChanged) {
                (applied - rules.toSet()).takeIf { it.isNotEmpty() }?.let { ReopenedScope(it, start) }
            } else null
            val resume = initial && !scopeChanged && !interrupted && options.checking(root) && index.canResume(root)
            if (initial) {
                if (!resume) book.reset(root)
                // A clean initial checkpoint is reusable only under the very same rules.
                if (scopeChanged || interrupted) options.recordIndexedRules(root, rules)
                options.setChecking(root, true)
            } else {
                book.invalidateInterrupted(root)
                if (scopeChanged && !interrupted) options.beginRuleChange(root)
            }
            val incompleteScopes = book.incompleteScopes(root)

            val pending = ArrayDeque<File>()
            val visited = HashSet<String>()
            val hot = LinkedHashSet<File>()
            fun excluded(file: File): Boolean {
                var part: File? = file
                while (part != null && part.path != root) {
                    if (ignore.excludes(part) || Boundaries.skipChild(vol, part)) return true
                    part = part.parentFile
                }
                return false
            }
            fun enqueue(file: File, priority: Boolean = false) {
                if (!Boundaries.within(file.path, root) || file.path in visited || excluded(file)) return
                visited.add(file.path)
                if (priority) {
                    pending.addFirst(file)
                    hot.add(file)
                } else pending.addLast(file)
            }

            if (request.scope >= Scope.FOREGROUND || initial) {
                enqueue(vol.dir)
                watchNames.asReversed().forEach { name ->
                    val dir = File(vol.dir, name)
                    if (dir.isDirectory) enqueue(dir, true)
                }
            }
            if (request.scope == Scope.FOREGROUND && !verify) {
                // A full verification already walks every checkpoint. The lighter
                // resume pass also needs directories whose confirmation was stopped.
                book.unconfirmed(root).forEach { enqueue(it, true) }
            }
            if ((request.media || request.scope >= Scope.FOREGROUND) && !initial) {
                val since = options.lastChange(root).takeIf { it in 1..start } ?: (start - DAY)
                for (dir in catalog.changedParents(vol, since)) enqueue(dir, true)
                // MediaStore can publish, trash or restore a row without touching either date.
                for (path in index.awaitingMedia(root)) enqueue(File(path), true)
            }
            request.directories.forEach { dir ->
                if (Boundaries.within(dir.path, root)) enqueue(dir, true)
            }
            if (pending.isEmpty() && !verify) continue
            val batch = index.begin(root, full = initial || exhaustive)
            var success = false
            var rootVerified = !initial
            var after = ""
            var checkBook = verify && (!initial || resume) && !exhaustive
            try {
                while (pending.isNotEmpty() || checkBook) {
                    context.ensureActive()
                    if (!stillGranted()) throw SecurityException()
                    if (pending.isEmpty()) {
                        val checkpoints = book.page(root, after)
                        checkBook = checkpoints.size == 256
                        for (item in checkpoints) {
                            after = item.path
                            if (item.path in visited) continue
                            val file = File(item.path)
                            if (excluded(file)) continue
                            if (Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                                file.parentFile?.let { enqueue(it) }
                                book.forget(item.path)
                                continue
                            }
                            val age = start - item.checked
                            if (item.checked == 0L || age !in 0 until DAY || item.stamp == 0L ||
                                file.lastModified() != item.stamp) enqueue(file)
                        }
                        continue
                    }
                    val dir = pending.removeFirst()
                    val stamp = dir.lastModified()
                    val prior = if (incompleteScopes.isEmpty()) null else generateSequence(dir) {
                        if (it.path == root) null else it.parentFile
                    }.mapNotNull { incompleteScopes[it.path] }.reduceOrNull { a, b -> a.plus(b) }
                    val restoring = when {
                        prior == null -> removed
                        removed == null -> prior
                        else -> prior.plus(removed)
                    }
                    val title = if (initial) "正在建立索引" else "正在核对文件"
                    val time = elapsed()
                    if (time - lastReport > 260) {
                        report(Progress(title, "已检查 $count 项 · ${vol.label}"))
                        lastReport = time
                    }
                    val safe = try {
                        Boundaries.checked(dir, listOf(vol))
                        dir.isDirectory
                    } catch (_: IOException) {
                        false
                    } catch (_: SecurityException) {
                        false
                    }
                    if (!safe) {
                        if (dir == vol.dir) throw IOException("存储卷暂不可用")
                        if (Files.notExists(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                            dir.parentFile?.let { enqueue(it) }
                            book.forget(dir.path)
                        } else {
                            skipped++
                            book.stage(root, dir, 0L, 0L, batch, restoring)
                        }
                        continue
                    }
                    // Walk ancestors only for a change of coverage, once per directory.
                    val directoryCutoff = restoring?.directoryCutoff(dir, root) ?: 0L
                    var media: MediaDirectory? = null
                    var complete = true
                    val chunk = ArrayList<Pair<File, Facts>>(192)
                    val retire = if (scopeChanged || interrupted) ArrayList<String>() else null
                    suspend fun markIgnored() {
                        if (retire.isNullOrEmpty()) return
                        context.ensureActive()
                        index.reconcileExcluded(batch, retire)
                        retire.clear()
                    }
                    suspend fun flush() {
                        if (chunk.isEmpty()) return
                        context.ensureActive()
                        val old = if (initial && !resume) emptyMap() else index.lookup(chunk.map { it.first.path })
                        if (media == null && chunk.any { !it.second.directory }) {
                            media = catalog.snapshot(vol, dir)
                        }
                        val evidence = HashMap<String, LifecycleEvidence>()
                        val now = System.currentTimeMillis()
                        val clock = elapsed()
                        val children = ArrayList<File>()
                        val rows = chunk.map { (f, attrs) ->
                            val prev = old[f.path]
                            val hint = media?.hints?.get(f.name)
                            media?.lifecycle?.get(f.name)?.let { evidence[f.path] = it }
                            val temporary = FileFacts.temporary(f.name)
                            val incomplete = temporary || hint?.pending == true || hint?.trashed == true
                            // The same inode can be overwritten in place. Stability checks size
                            // and mtime as well, and preserves an existing baseline while writing.
                            val settling = stability.waitFor(f.path, attrs, prev, incomplete,
                                initial, f.path in request.closed, clock)
                            if (settling) {
                                retry.add(dir)
                                // One pass must be able to settle the whole observed batch.
                                // Waking once per chunk could exhaust the three-round limit.
                                retryAt = maxOf(retryAt, stability.nextCheck(f.path, clock))
                            } else if (!attrs.directory && !temporary && hint?.pending == true &&
                                !hint.trashed && f.path in request.closed) {
                                // CLOSE_WRITE can beat MediaStore publication. Allow just one
                                // read-only follow-up per close if its notification goes missing.
                                // It carries no close hint and cannot release a positive flag.
                                retry.add(dir)
                                publicationAt = minOf(publicationAt, clock + PUBLICATION_RECHECK)
                            }
                            if (attrs.directory) {
                                children.add(f)
                                if (prev != null && (!prev.dir || prev.identity != attrs.identity)) {
                                    book.forget(f.path)
                                }
                            }
                            val entry = FileFacts.entry(f, root, attrs.directory, attrs.bytes, attrs.modified,
                                attrs.identity, now, hint, prev, settling)
                            // Treat first coverage like a baseline. We still require
                            // stability and never convert an observed transfer to history.
                            if (restoring != null && prev == null && !attrs.directory &&
                                !incomplete && f.path !in request.closed &&
                                restoring.historical(f, directoryCutoff, entry.added)
                            ) entry.copy(baseline = true) else entry
                        }
                        index.upsertObserved(batch, rows, evidence)
                        count += rows.size
                        val all = exhaustive || initial && !resume
                        // Retry only branches not yet verified under the current scope.
                        // A permanently unreadable sibling must not force a full scan on resume.
                        val changedChildren = if (all) emptySet() else book.changed(root, children, prior?.since ?: 0L)
                        for (child in children) {
                            if (all || child.path in changedChildren) enqueue(child)
                            if (dir in hot && watches.size < 48 &&
                                !FileFacts.hidden(child.path.removePrefix(root))) watches.add(child)
                        }
                        book.track(root, children)
                        chunk.clear()
                        val tick = elapsed()
                        if (tick - lastRefresh > 1250) {
                            changed()
                            lastRefresh = tick
                        }
                    }
                    try {
                        Files.newDirectoryStream(dir.toPath()).use { stream ->
                            for (path in stream) {
                                context.ensureActive()
                                val file = path.toFile()
                                if (Boundaries.skipChild(vol, file)) continue
                                if (ignore.excludes(file)) {
                                    // The user explicitly removed this entry from search.
                                    // Defer retirement to index.finish just like an ordinary
                                    // listing, even when another child's attributes are denied.
                                    if (retire != null) {
                                        retire.add(file.path)
                                        if (retire.size == 192) markIgnored()
                                    }
                                    // Older clients could relocate an indexed child under a
                                    // never-indexed folder. Listing its parent cannot prune
                                    // these orphaned rows. Do not traverse or modify it.
                                    if (exhaustive && !initial && Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
                                        && index.get(file.path) == null
                                    ) index.forget(file.path)
                                    continue
                                }
                                val attrs = try {
                                    readFacts(file)
                                } catch (_: ErrnoException) {
                                    complete = false
                                    null
                                } catch (_: SecurityException) {
                                    complete = false
                                    null
                                } ?: continue
                                chunk.add(file to attrs)
                                if (chunk.size == 192) flush()
                            }
                        }
                        flush()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: DirectoryIteratorException) {
                        complete = false
                    } catch (_: IOException) {
                        complete = false
                    } catch (_: SecurityException) {
                        complete = false
                    }
                    context.ensureActive()
                    if (!stillGranted()) throw SecurityException()
                    markIgnored()
                    if (complete && dir.isDirectory && dir.canRead() && dir.lastModified() == stamp) {
                        val pruning = index.reconcileDirectory(batch, dir.path)
                        // An interrupted first scan may resume committed children. A directory
                        // with pending removals needs another enumeration before it is clean.
                        val revisit = dir in retry || initial && pruning
                        book.stage(root, dir, stamp, if (revisit) 0L else System.currentTimeMillis(),
                            batch, incompleteScopes[dir.path])
                        if (dir == vol.dir) rootVerified = true
                    } else {
                        skipped++
                        // Retry only this unreadable scope. A failed sibling cannot
                        // certify either the old mask or the newly visible files.
                        book.stage(root, dir, 0L, 0L, batch, restoring)
                        if (dir.lastModified() != stamp && retry.size < 256) {
                            retry.add(dir)
                            retryAt = maxOf(retryAt, elapsed() + 1450L)
                        }
                    }
                }
                if (!rootVerified || !vol.dir.canRead() || !stillGranted()) {
                    throw IOException("存储卷未完成核对")
                }
                index.finish(batch, true)
                success = true
                book.commit(root, batch)
                if (!initial && (scopeChanged || interrupted) && exhaustive) options.recordIndexedRules(root, rules)
                if (initial) options.setChecking(root, false)
                if (request.media || request.scope >= Scope.FOREGROUND) options.markChange(root, start)
            } catch (failure: Exception) {
                // A corrupt/full database can also reject rollback bookkeeping. Report the
                // original failure and let the next begin() retire the interrupted token.
                if (!success) withContext(NonCancellable) {
                    try {
                        index.finish(batch, false)
                    } catch (cleanup: Exception) {
                        if (cleanup !== failure) failure.addSuppressed(cleanup)
                    }
                }
                throw failure
            }
        }
        if (request.scope >= Scope.VERIFY) index.maintenance()
        val due = if (retryAt == 0L) publicationAt else minOf(publicationAt, retryAt)
        return ScanOutcome(count, skipped, retry, watches, due)
    }

    private companion object {
        const val DAY = 86_400_000L
        const val PUBLICATION_RECHECK = 450L
    }
}
