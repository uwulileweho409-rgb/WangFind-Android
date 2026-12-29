package com.wangfind.android.storage

import android.os.Build
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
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
    val refreshWatches: Boolean = false,
    val sourceRulesChanged: Boolean = false,
    val forceSourceRefresh: Boolean = false,
    val auditCheckpoints: Boolean = false,
    val shallow: Boolean = false,
    // Local mutations may name exact tree roots. Parents remain single-level
    // observations even when merged with other edits or browsing requests.
    val publishedTrees: Set<File> = emptySet()
) {
    /** A local observation never coalesces with bootstrap or volume-wide requests. */
    val isLocal: Boolean
        get() = shallow && scope == Scope.EVENTS && !media && !auditCheckpoints &&
            !refreshWatches && !sourceRulesChanged && !forceSourceRefresh
}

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
    val retryAt: Long,
    val directoriesEnumerated: Int = 0,
    val entriesEnumerated: Long = 0L,
    val mediaPending: Boolean = false
)

/** A directory mtime alone is not evidence of a stable listing on shared storage. */
private fun directoryProof(dir: File): String? {
    if (Build.VERSION.SDK_INT < 27) return null
    return try {
        val stat = Os.lstat(dir.path)
        if (!OsConstants.S_ISDIR(stat.st_mode) || stat.st_dev <= 0 || stat.st_ino <= 0) return null
        val change = stat.st_ctim ?: return null
        val modified = stat.st_mtim ?: return null
        // Fall back on coarse or missing timestamps, e.g. emulated FAT volumes.
        if (change.tv_sec <= 0 || modified.tv_sec <= 0 ||
            change.tv_nsec !in 1L..999_999_999L || modified.tv_nsec !in 1L..999_999_999L) return null
        "${stat.st_dev}:${stat.st_ino}:${change.tv_sec}:${change.tv_nsec}:${modified.tv_sec}:${modified.tv_nsec}"
    } catch (_: ErrnoException) {
        null
    } catch (_: RuntimeException) {
        null
    }
}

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
    private val mediaEpoch: (Volume) -> String? = book::mediaEpoch,
    private val folderProof: (File) -> String? = ::directoryProof,
    private val stillGranted: () -> Boolean
) {
    private val stability = Stability()

    suspend fun scan(
        volumes: List<Volume>, request: Request, report: (Progress) -> Unit,
        changed: () -> Unit
    ): ScanOutcome = scan(volumes, request, report, changed,
        SourceRules.registryReadable(), SourceRules.snapshot(), FileFacts.visibleAppLabelsSnapshot())

    suspend fun scan(
        volumes: List<Volume>, request: Request, report: (Progress) -> Unit,
        changed: () -> Unit, registryReady: Boolean, sourceRules: List<SourceRule>,
        appLabels: Map<String, String>
    ): ScanOutcome {
        val rules = options.ignored
        val ignore = IgnoreRules(rules)
        val retry = linkedSetOf<File>()
        var retryAt = 0L
        var publicationAt = Long.MAX_VALUE
        val watches = linkedSetOf<File>()
        var count = 0L
        var skipped = 0
        var directoriesEnumerated = 0
        var entriesEnumerated = 0L
        var mediaPending = false
        var lastReport = 0L
        var lastRefresh = 0L
        val context = currentCoroutineContext()
        for (vol in volumes) {
            context.ensureActive()
            if (!stillGranted()) throw SecurityException()
            val root = vol.root
            fun excluded(file: File): Boolean {
                var part: File? = file
                while (part != null && part.path != root) {
                    if (ignore.excludes(part) || Boundaries.skipChild(vol, part)) return true
                    part = part.parentFile
                }
                return false
            }
            // A UI folder refresh is a distinct observation, never a bootstrap,
            // root audit or a scan of any other mounted volume. First indexing has
            // its own foreground/worker request; browsing must work before it.
            val local = request.isLocal
            if (local && request.directories.none { Boundaries.within(it.path, root) }) continue
            if (local && !index.isReady(root)) {
                // Do not bootstrap from a local request. A preempted baseline may
                // nevertheless reuse an earlier staged listing at the same mtime.
                // Make the exact local paths due on resume, including new trees.
                if (options.checking(root) && index.canResume(root)) {
                    val dirs = request.directories.filter { Boundaries.within(it.path, root) && !excluded(it) }
                    book.track(root, dirs, dirs.mapTo(hashSetOf()) { it.path },
                        includeStaged = true, deferredTrees = dirs.filter { it in request.publishedTrees })
                }
                continue
            }
            if (request.scope == Scope.REBUILD) {
                index.reset(root)
                book.reset(root)
                options.setChecking(root, false)
                options.clearMediaCursor(root)
            }
            val initial = !index.isReady(root)
            val verify = request.scope >= Scope.VERIFY || initial || request.auditCheckpoints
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
                if (!local && scopeChanged && !interrupted) options.beginRuleChange(root)
            }
            val incompleteScopes = book.incompleteScopes(root)

            val pending = ArrayDeque<File>()
            val visited = HashSet<String>()
            val hot = LinkedHashSet<File>()
            val reusable = HashSet<File>()
            var mediaComplete = true
            var dateComplete = true
            val skippedBefore = skipped
            val consultMedia = request.media || request.scope >= Scope.FOREGROUND
            val generation = if (consultMedia) catalog.generation(vol) else null
            var delta: MediaDelta? = null
            val lightweight = request.scope == Scope.FOREGROUND && !initial && !exhaustive && registryReady &&
                !request.media && !request.refreshWatches && request.closed.isEmpty() &&
                request.directories.isEmpty() && request.invalidated.isEmpty() &&
                !request.forceSourceRefresh && !request.sourceRulesChanged && incompleteScopes.isEmpty()
            val epoch by lazy(LazyThreadSafetyMode.NONE) { mediaEpoch(vol) }
            fun enqueue(file: File, priority: Boolean = false, front: Boolean = priority) {
                if (!Boundaries.within(file.path, root) || file.path in visited || excluded(file)) return
                visited.add(file.path)
                if (front) pending.addFirst(file) else pending.addLast(file)
                if (priority) hot.add(file)
            }

            if (request.scope >= Scope.FOREGROUND || initial) {
                enqueue(vol.dir)
                watchNames.asReversed().forEach { name ->
                    val dir = File(vol.dir, name)
                    if (dir.isDirectory) {
                        enqueue(dir, true)
                        if (lightweight) reusable.add(dir)
                    }
                }
            }
            if (request.scope == Scope.FOREGROUND && !verify) {
                // A full verification already walks every checkpoint. The lighter
                // resume pass also needs directories whose confirmation was stopped.
                book.unconfirmed(root).forEach { enqueue(it, true) }
            }
            if (consultMedia && !initial) {
                val since = options.lastChange(root).takeIf { it in 1..start } ?: (start - DAY)
                val currentGeneration = generation
                if (currentGeneration != null) {
                    delta = catalog.generationChanges(vol, options.mediaCursor(root), currentGeneration)
                }
                if (delta?.more == true || delta?.uncertainEmpty == true || currentGeneration != null && delta == null) {
                    mediaComplete = false
                }
                val changedParents = if (delta == null || delta.uncertainEmpty ||
                    request.media && delta.parents.isEmpty()) {
                    // Some providers return a null/empty cursor, omit columns or
                    // advance the generation for a deleted row. Dates are merely
                    // supplemental; a periodic filesystem checkpoint audit is still required.
                    catalog.changedParents(vol, since, onIncomplete = { mediaComplete = false; dateComplete = false })
                } else delta.parents
                for (dir in changedParents) {
                    reusable.remove(dir)
                    enqueue(dir, true)
                }
                // MediaStore can publish, trash or restore a row without touching either date.
                for (path in index.awaitingMedia(root)) {
                    val dir = File(path)
                    reusable.remove(dir)
                    enqueue(dir, true)
                }
            }
            val mediaPage = delta
            // Priority inserts at the front. Register deeper local requests
            // first so a parent detects a changed directory identity before
            // the new children are written under that path.
            val requested = if (local && request.directories.size > 1)
                request.directories.sortedByDescending { it.path.length } else request.directories
            requested.forEach { dir ->
                if (Boundaries.within(dir.path, root)) enqueue(dir, true)
            }
            if (pending.isEmpty() && !verify) {
                // Only discarded/out-of-scope provider rows remain. No file
                // observation is needed, but never certify an empty uncertain page.
                if (mediaPage != null && !mediaPage.uncertainEmpty && stillGranted()) {
                    val confirmedGeneration = catalog.generation(vol)
                    if (confirmedGeneration != null && confirmedGeneration.version == mediaPage.checkpoint.version &&
                        confirmedGeneration.value >= mediaPage.checkpoint.through && stillGranted()) {
                        options.recordMediaCursor(root, mediaPage.checkpoint)
                        // The provider advanced after the frozen page was read.
                        // Even if all its rows were excluded, the next generation
                        // may contain an authorized file: queue a bounded follow-up.
                        mediaPending = mediaPending || mediaPage.more ||
                            confirmedGeneration.value > mediaPage.checkpoint.through
                    }
                }
                continue
            }
            val batch = index.begin(root, full = initial || exhaustive)
            var success = false
            var rootVerified = !initial
            var after = ""
            var checkBook = verify && (!initial || resume) && !exhaustive
            val missingCheckpoints = LinkedHashMap<File, File>()
            val replacedCheckpoints = LinkedHashMap<File, File>()
            val completedDirectories = HashMap<File, Pair<Long, String?>>()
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
                                file.parentFile?.takeIf { Boundaries.within(it.path, root) }?.let {
                                    missingCheckpoints[file] = it
                                    enqueue(it)
                                }
                                continue
                            }
                            if (Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) ||
                                Files.isSymbolicLink(file.toPath())) {
                                file.parentFile?.takeIf { Boundaries.within(it.path, root) }?.let {
                                    replacedCheckpoints[file] = it
                                    enqueue(it)
                                }
                                continue
                            }
                            val age = start - item.checked
                            if (item.checked == 0L || age !in 0 until DAY || item.stamp == 0L ||
                                file.lastModified() != item.stamp ||
                                item.proof != null && folderProof(file) != item.proof) enqueue(file)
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
                            dir.parentFile?.takeIf { Boundaries.within(it.path, root) }?.let { parent ->
                                missingCheckpoints[dir] = parent
                                if (local) book.track(root, listOf(parent), setOf(parent.path))
                                else enqueue(parent)
                            }
                        } else if (Files.isRegularFile(dir.toPath(), LinkOption.NOFOLLOW_LINKS) ||
                            Files.isSymbolicLink(dir.toPath())) {
                            dir.parentFile?.takeIf { Boundaries.within(it.path, root) }?.let { parent ->
                                replacedCheckpoints[dir] = parent
                                if (local) book.track(root, listOf(parent), setOf(parent.path))
                                else enqueue(parent)
                            }
                        } else {
                            skipped++
                            book.stage(root, dir, 0L, 0L, batch, restoring)
                        }
                        continue
                    }
                    // A short foreground resume can reuse a published large listing. Never
                    // renew its lifetime on a hit. A cold audit still visits all checkpoints.
                    val isHot = dir.path.removePrefix("$root/") in watchNames
                    val time = elapsed()
                    val beforeProof = folderProof(dir)
                    val token = if (isHot && registryReady && mediaComplete && request.scope >= Scope.FOREGROUND) {
                        epoch?.let { version -> beforeProof?.let { "$it:$version" } }
                    } else null
                    if (token != null && dir in reusable && dir.canRead()) {
                        val children = book.hotChildren(root, dir, stamp, time, token)
                        if (children != null && !index.hasPendingDirectChild(dir.path) &&
                            children.all { it.parentFile == dir && it.name != "." && it.name != ".." &&
                                !excluded(it) && Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS) } &&
                            book.changed(root, children).isEmpty() &&
                            folderProof(dir)?.let { "$it:$epoch" } == token) {
                            for (child in children) {
                                if (watches.size < 48 && !FileFacts.hidden(child.path.removePrefix(root))) {
                                    watches.add(child)
                                }
                            }
                            continue
                        }
                    }
                    // An interrupted event or manual scan must never leave an old proof reusable.
                    if (isHot) book.invalidateHot(dir)
                    val countBefore = count
                    var directoryCount = 0
                    fun reportProgress(now: Long) {
                        if (now - lastReport > 260) {
                            val title = if (initial) "正在建立索引" else "正在核对文件"
                            report(Progress(title, "已检查 $count 项 · ${vol.label}"))
                            lastReport = now
                        }
                    }
                    reportProgress(time)
                    // Walk ancestors only for a change of coverage, once per directory.
                    val directoryCutoff = restoring?.directoryCutoff(dir, root) ?: 0L
                    // Relocated folders can retain timestamps and have no matching
                    // row at the destination. A checkpoint cannot exclude a branch
                    // of an explicitly published tree, even on coarse filesystems.
                    val published = local && request.publishedTrees.isNotEmpty() &&
                        generateSequence(dir) { if (it.path == root) null else it.parentFile }
                            .any { it in request.publishedTrees }
                    val shallow = local && !published
                    var media: MediaDirectory? = null
                    var complete = true
                    val chunk = ArrayList<Pair<File, Facts>>(192)
                    val retire = if (!local && (scopeChanged || interrupted)) ArrayList<String>() else null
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
                            if (prev?.dir == true && !attrs.directory) replacedCheckpoints[f] = dir
                            if (attrs.directory) {
                                directoryCount++
                                children.add(f)
                                if (prev != null && (!prev.dir || prev.identity != attrs.identity)) {
                                    book.forget(f.path)
                                }
                            }
                            val entry = FileFacts.entry(f, root, attrs.directory, attrs.bytes, attrs.modified,
                                attrs.identity, now, hint, prev, settling, sourceRules, appLabels, registryReady)
                            // Treat first coverage like a baseline. We still require
                            // stability and never convert an observed transfer to history.
                            if (restoring != null && prev == null && !attrs.directory &&
                                !incomplete && f.path !in request.closed &&
                                restoring.historical(f, directoryCutoff, entry.added)
                            ) entry.copy(baseline = true) else entry
                        }
                        index.upsertObserved(batch, rows, evidence, registryReady, sourceRules, appLabels)
                        count += rows.size
                        val all = published || exhaustive || initial && !resume
                        // Retry only branches not yet verified under the current scope.
                        // A permanently unreadable sibling must not force a full scan on resume.
                        val changedChildren = if (all) emptySet() else book.changed(root, children, prior?.since ?: 0L)
                        for (child in children) {
                            // A merged browser request may already be waiting
                            // for a deep descendant. Visit the intermediate
                            // ancestors first, without making them hot watches.
                            if (!shallow && (all || child.path in changedChildren)) enqueue(child, front = published)
                            if (dir in hot && watches.size < 48 &&
                                !FileFacts.hidden(child.path.removePrefix(root))) watches.add(child)
                        }
                        book.track(root, children, if (shallow) changedChildren else emptySet())
                        chunk.clear()
                        val tick = elapsed()
                        reportProgress(tick)
                        if (tick - lastRefresh > 1250) {
                            changed()
                            lastRefresh = tick
                        }
                    }
                    try {
                        Files.newDirectoryStream(dir.toPath()).use { stream ->
                            directoriesEnumerated++
                            for (path in stream) {
                                entriesEnumerated++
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
                    val afterProof = folderProof(dir)
                    val unchanged = dir.lastModified() == stamp && (beforeProof == null || beforeProof == afterProof)
                    if (complete && dir.isDirectory && dir.canRead() && unchanged) {
                        val pruning = index.reconcileDirectory(batch, dir.path)
                        // An interrupted first scan may resume committed children. A directory
                        // with pending removals needs another enumeration before it is clean.
                        val revisit = dir in retry || initial && pruning
                        val checked = if (revisit) 0L else System.currentTimeMillis()
                        book.stage(root, dir, stamp, checked, batch, incompleteScopes[dir.path],
                            afterProof?.takeIf { beforeProof == it })
                        completedDirectories[dir] = stamp to afterProof
                        if (token != null && !revisit && count - countBefore >= 192 && directoryCount <= 192 &&
                            folderProof(dir)?.let { "$it:$epoch" } == token) {
                            book.rememberHot(dir, checked, time, token, directoryCount)
                        }
                        if (dir == vol.dir) rootVerified = true
                    } else {
                        skipped++
                        // Retry only this unreadable scope. A failed sibling cannot
                        // certify either the old mask or the newly visible files.
                        book.stage(root, dir, 0L, 0L, batch, restoring)
                        if (!unchanged && retry.size < 256) {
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
                // Checkpoint retirement follows a successful parent listing and
                // index commit, not a missing-looking child under a revoked grant.
                suspend fun retireDescendants(path: File, parent: File, missing: Boolean) {
                    context.ensureActive()
                    if (!stillGranted()) throw SecurityException()
                    val (stamp, proof) = completedDirectories[parent] ?: return
                    // Direct browsing can leave children without a row for this
                    // directory. The parent's normal stale-row sweep cannot find
                    // them. Revalidate inside the serialized write and preserve
                    // any replacement at the same path.
                    fun confirmed(): Boolean {
                        context.ensureActive()
                        if (!stillGranted()) return false
                        Boundaries.checked(parent, listOf(vol))
                        if (!parent.isDirectory || !parent.canRead() || parent.lastModified() != stamp ||
                            proof != null && folderProof(parent) != proof) return false
                        val target = path.toPath()
                        return if (missing) Files.notExists(target, LinkOption.NOFOLLOW_LINKS)
                        else Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(target)
                    }
                    if (index.forgetDescendants(path.path, root, ::confirmed)) book.forget(path.path)
                }
                for ((missing, parent) in missingCheckpoints) retireDescendants(missing, parent, missing = true)
                for ((replaced, parent) in replacedCheckpoints) retireDescendants(replaced, parent, missing = false)
                if (!initial && (scopeChanged || interrupted) && exhaustive) options.recordIndexedRules(root, rules)
                if (initial) options.setChecking(root, false)
                if (consultMedia && skipped == skippedBefore && stillGranted()) {
                    // A provider cursor never certifies physical absence. A partial
                    // or cancelled filesystem pass cannot advance either watermark.
                    val confirmedGeneration = if (generation != null) catalog.generation(vol) else null
                    if (initial && !resume && generation != null &&
                        confirmedGeneration != null && confirmedGeneration.version == generation.version && confirmedGeneration.value >= generation.value) {
                        options.recordMediaCursor(root, MediaCursor(generation.version, generation.value, generation.value, 0L))
                        mediaPending = mediaPending || confirmedGeneration.value > generation.value
                    } else if (mediaPage != null && confirmedGeneration != null && confirmedGeneration.version == mediaPage.checkpoint.version &&
                        confirmedGeneration.value >= mediaPage.checkpoint.through &&
                        (!mediaPage.uncertainEmpty || request.auditCheckpoints || request.scope >= Scope.VERIFY)) {
                        options.recordMediaCursor(root, mediaPage.checkpoint)
                        mediaPending = mediaPending || mediaPage.more || confirmedGeneration.value > mediaPage.checkpoint.through
                    }
                    if (dateComplete && mediaPage?.more != true) options.markChange(root, start)
                }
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
        return ScanOutcome(count, skipped, retry, watches, due, directoriesEnumerated, entriesEnumerated, mediaPending)
    }

    private companion object {
        const val DAY = 86_400_000L
        const val PUBLICATION_RECHECK = 450L
    }
}
