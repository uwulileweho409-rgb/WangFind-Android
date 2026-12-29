package com.wangfind.android.storage

import android.content.Context
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteFullException
import android.os.SystemClock
import com.wangfind.android.index.FileIndex
import com.wangfind.android.model.Progress
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Single writer for all observer, UI and deferred scan requests. */
class SyncEngine internal constructor(
    private val app: Context,
    private val scope: CoroutineScope,
    private val index: FileIndex,
    private val options: UserOptions,
    private val checkpoints: Lazy<DirectoryBook> = lazy { DirectoryBook(app) }
) {
    private val gate = Mutex()
    private val signals = Channel<Unit>(Channel.CONFLATED)
    private val book by checkpoints
    internal val browser by lazy { Browser(index, book, options) }
    private val scanner by lazy { Scanner(index, book, MediaCatalog(app), options) { Volumes.granted(app) } }
    // A deliberate stop replaces the queue. Work already waiting for gate still
    // belongs to the retired queue; new observations can proceed immediately.
    @Volatile private var aggregator = ReconcileQueue()
    private val foreground = AtomicBoolean(false)
    private val visibilityRevision = AtomicLong()
    private val watch = ForegroundWatch(app, ::observed) {
        if (foreground.get()) updateForeground()
    }
    // UI directory reads do not wait for the SQLite writer or a scan to complete.
    private val _directoryChanges = MutableSharedFlow<Set<File>>(
        extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    internal val directoryChanges = _directoryChanges.asSharedFlow()
    private val _lastLocalScan = MutableStateFlow<LocalScanAudit?>(null)
    internal val lastLocalScan = _lastLocalScan.asStateFlow()
    private val localScanSequence = AtomicLong()
    private val _progress = MutableStateFlow<Progress?>(null)
    val progress = _progress.asStateFlow()
    private val _roots = MutableStateFlow<List<Volume>?>(null)
    val roots = _roots.asStateFlow()
    // StateFlow can conflate revoked -> restored into the same list of roots.
    private val _validation = MutableStateFlow(0L)
    internal val validation = _validation.asStateFlow()
    private val _revision = MutableStateFlow(0L)
    val revision = _revision.asStateFlow()
    private val _sourceLabels = MutableStateFlow<List<String>>(emptyList())
    internal val sourceLabels = _sourceLabels.asStateFlow()
    private var lastSourceLabels = -1L
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 12)
    val messages = _messages.asSharedFlow()
    // Announce an edit and register a scan atomically, without holding a monitor
    // during cancellation, I/O or suspension. The mutex still owns all real work.
    private val admission = Any()
    private val editors = MutableStateFlow(0)
    private class ActivePass(val job: Job, @Volatile var request: Request, val owner: ReconcileQueue)
    @Volatile private var active: ActivePass? = null
    @Volatile private var current: Set<File> = emptySet()
    private val windows = mutableMapOf<Any, Set<File>>()
    @Volatile private var extra: Set<File> = emptySet()
    private val resumePolicy = ResumePolicy(app)
    // Only accessed by the single writer. Remounts and revoked access always force verification.
    private var lastVerify = -1L
    private var lastAudit = -1L
    @Volatile private var requireVerification = false
    @Volatile private var initialized = false
    private var delayed: Job? = null
    private var delayedAt = Long.MAX_VALUE
    private var mediaContinuation: Job? = null
    private val confirmationBatch = ReconcileQueue()
    // Accessed only while holding gate; package metadata is queried once per process or explicit edit.
    private var sourceRegistryObserved = false
    private var sourceRegistryReadable = false
    private var appliedSourceRevision: Long? = null
    private val registryFingerprint = RegistryFingerprint()

    init {
        // Wait for the owner's children, including any in-flight edit, before
        // releasing the SQLite helper. Never create a database just to close it.
        scope.coroutineContext[Job]?.invokeOnCompletion {
            foreground.set(false)
            signals.close()
            watch.stop()
            if (checkpoints.isInitialized()) checkpoints.value.close()
        }
        scope.launch(Dispatchers.IO) {
            for (token in signals) {
                // Bounded window rather than an unbounded debounce during bulk extraction.
                val owner = aggregator
                val edits = owner.edits
                val request = owner.next() ?: continue
                val child = launch {
                    try {
                        reconcile(request, owner, edits)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: SecurityException) {
                        lostGrant()
                    } catch (_: SQLiteFullException) {
                        _messages.tryEmit("设备空间不足，索引已暂停。未改动原文件。")
                    } catch (_: Exception) {
                        if (!Volumes.granted(app)) lostGrant()
                        else _messages.tryEmit("部分位置暂时无法核对，可稍后刷新。")
                    } finally {
                        if (request.refreshWatches) updateWatch()
                    }
                }
                child.join()
                // One conflated wake can represent both independent queues.
                if (aggregator.hasPending()) signals.trySend(Unit)
            }
        }
    }

    private fun changed() {
        _revision.update { it + 1 }
    }

    private fun schedule(request: Request) {
        synchronized(admission) { aggregator.add(request) }
        signals.trySend(Unit)
    }

    private fun observed(request: Request) {
        if (!foreground.get()) return
        val watched = current
        val mounted = _roots.value.orEmpty()
        // Direct observer parents also serve visible search/inbox results. The
        // open panes receive their own invalidation when an ancestor is replaced.
        // Media-only callbacks carry no verified file path.
        val affected = if (request.media) watched else request.directories +
            request.invalidated.mapNotNull { File(it).parentFile } +
            watched.filter { dir -> request.invalidated.any { Boundaries.within(dir.path, it) } }
        val authorized = affected.filterTo(linkedSetOf()) { dir ->
            dir.isAbsolute && mounted.any { Boundaries.within(dir.path, it.root) }
        }
        if (authorized.isNotEmpty()) _directoryChanges.tryEmit(authorized)
        schedule(request)
    }

    fun foreground(visible: Boolean) {
        foreground.set(visible)
        if (!visible) stopConfirmations()
        updateForeground()
    }

    private fun updateForeground() {
        val revision = visibilityRevision.incrementAndGet()
        scope.launch(Dispatchers.IO) {
            if (revision != visibilityRevision.get()) return@launch
            if (!foreground.get()) {
                watch.stop()
                return@launch
            }
            try {
                if (!Volumes.granted(app)) {
                    lostGrant()
                    return@launch
                }
                val found = try {
                    Volumes.list(app)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: IllegalStateException) {
                    // The service may still be restarting after the settings handoff.
                    // Revalidate even if the prior list was empty so the UI can offer retry.
                    emptyList()
                }
                if (revision != visibilityRevision.get() || !foreground.get()) return@launch
                if (!Volumes.granted(app)) {
                    lostGrant()
                    return@launch
                }
                if (found != _roots.value) {
                    if (_roots.value != null) {
                        requireVerification = true
                        resumePolicy.invalidate()
                    }
                    active?.job?.cancel()
                    _sourceLabels.value = emptyList()
                    index.setRoots(found.map { it.root }.toSet())
                    _roots.value = found
                    initialized = false
                    extra = emptySet()
                    watch.stop()
                }
                _validation.update { it + 1 }
                if (found.isEmpty()) return@launch
                updateWatch()
                // Do not enqueue an irrevocable VERIFY while a previous pass is still running.
                schedule(Request(Scope.FOREGROUND, auditCheckpoints = true))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SecurityException) {
                lostGrant()
            } catch (_: RuntimeException) {
                if (!Volumes.granted(app)) lostGrant()
                else _messages.tryEmit("存储设备暂不可用，可稍后刷新。")
            }
        }
    }

    private suspend fun lostGrant() {
        requireVerification = true
        resumePolicy.invalidate()
        retireQueue()?.job?.takeIf { it != currentCoroutineContext().job }?.cancel()
        index.setRoots(emptySet())
        _sourceLabels.value = emptyList()
        _roots.value = emptyList()
        synchronized(windows) {
            windows.clear()
            current = emptySet()
        }
        extra = emptySet()
        initialized = false
        stopConfirmations()
        watch.stop()
        changed()
    }

    internal fun mediaPublished(folders: Set<File>) {
        // MediaPublisher only announces committed regular files.
        refreshDirectories(folders)
    }

    fun currentFolder(folder: File?) = currentFolders(setOfNotNull(folder))

    /** An empty set is a visible screen without open folders. Null detaches
     * just this window, for example when closing the system file picker. */
    internal fun window(owner: Any, folders: Set<File>?, resumed: Boolean = false) = synchronized(windows) {
        if (folders != null) windows[owner] = folders
        else if (windows.remove(owner) == null) return@synchronized
        currentFolders(windows.values.flatMapTo(linkedSetOf()) { it })
        if (windows.isEmpty()) foreground(false)
        else if (resumed || !foreground.get()) foreground(true)
    }

    /** Both panes have independent direct directory views. Keep both watched. */
    fun currentFolders(folders: Set<File>) {
        val next = folders.filterTo(linkedSetOf()) { it.isAbsolute }
        val previous = current
        if (previous == next) return
        current = next
        scope.launch(Dispatchers.IO) {
            updateWatch()
            if (foreground.get()) refreshDirectories((next - previous).intersect(current))
        }
    }

    private fun updateWatch() {
        val volumes = _roots.value.orEmpty()
        if (foreground.get() && volumes.isNotEmpty()) {
            try {
                watch.update(volumes, current, extra)
                if (!foreground.get()) watch.stop()
            } catch (_: RuntimeException) {
                _messages.tryEmit("部分实时监听不可用，仍可手动刷新。")
            }
        }
    }

    /** Check immediate children only. Scanner still verifies each parent against live grants. */
    internal fun refreshDirectories(folders: Set<File>) {
        val mounted = _roots.value.orEmpty()
        if (folders.isEmpty() || mounted.isEmpty()) return
        val allowed = folders.filterTo(linkedSetOf()) { dir ->
            dir.isAbsolute && mounted.any { Boundaries.within(dir.path, it.root) }
        }
        if (allowed.isNotEmpty()) schedule(Request(directories = allowed, shallow = true))
    }

    internal fun checkRecentChanges() = schedule(Request(Scope.FOREGROUND))

    fun refresh(rebuild: Boolean = false) {
        if (rebuild) cancel()
        schedule(Request(if (rebuild) Scope.REBUILD else Scope.REFRESH))
    }

    fun sourceRulesChanged(force: Boolean = false) {
        // Pure source edits need no filesystem scan unless their effective selectors
        // changed. The explicit retry may refresh MediaStore hints and launcher labels.
        schedule(Request(sourceRulesChanged = true, forceSourceRefresh = force))
    }

    private fun prepareSourceRegistry(reload: Boolean, refreshLabels: Boolean): Boolean {
        if (sourceRegistryObserved && sourceRegistryReadable && SourceRules.registryReadable() &&
            !reload && !refreshLabels) return true
        val first = !sourceRegistryObserved
        val recovering = !sourceRegistryReadable || !SourceRules.registryReadable()
        sourceRegistryObserved = true
        sourceRegistryReadable = runCatching { SourceRuleStore(app).load() }.isSuccess
        if (!sourceRegistryReadable) {
            SourceRules.markRegistryUnreadable()
            if (first || !recovering || reload || refreshLabels) {
                _messages.tryEmit("来源规则暂时无法读取，已保留原设置和已知来源；恢复后将重新核对。")
            }
            return false
        }
        // Package visibility is restricted by Android. Refresh once at startup, on
        // recovery or explicit user refresh, not on each icon-only preference save.
        if (first || recovering || refreshLabels) {
            runCatching { visibleSourceApps(app).associate { it.packageName to it.label } }
                .onSuccess { FileFacts.replaceVisibleAppLabels(it) }
        }
        return true
    }

    fun cancel() {
        retireQueue()?.job?.cancel()
        stopConfirmations()
    }

    private fun retireQueue(): ActivePass? = synchronized(admission) {
        val old = aggregator
        aggregator = ReconcileQueue()
        old.clear()
        active.also { active = null }
    }

    @Synchronized private fun stopConfirmations() {
        mediaContinuation?.cancel()
        mediaContinuation = null
        delayed?.cancel()
        delayed = null
        delayedAt = Long.MAX_VALUE
        confirmationBatch.clear()
    }

    @Synchronized private fun verifyLater(dirs: Set<File>, round: Int, dueAt: Long, shallow: Boolean) {
        if (!foreground.get() || dirs.isEmpty() || round > 3) return
        confirmationBatch.add(Request(directories = dirs, confirmations = round, shallow = shallow))
        if (delayed?.isActive == true && delayedAt <= dueAt) return
        delayed?.cancel()
        delayedAt = dueAt
        delayed = scope.launch(Dispatchers.IO) {
            delay((dueAt - SystemClock.elapsedRealtime()).coerceAtLeast(1))
            val job = currentCoroutineContext().job
            synchronized(this@SyncEngine) {
                if (delayed === job) {
                    delayed = null
                    delayedAt = Long.MAX_VALUE
                    while (true) {
                        val next = confirmationBatch.drain() ?: break
                        if (foreground.get()) schedule(next)
                    }
                }
            }
        }
    }

    /** Bounded generation pagination yields to UI/observer work between pages. */
    @Synchronized private fun continueMediaLater() {
        if (!foreground.get() || mediaContinuation?.isActive == true) return
        mediaContinuation = scope.launch(Dispatchers.IO) {
            delay(1500L)
            val job = currentCoroutineContext().job
            synchronized(this@SyncEngine) {
                if (mediaContinuation === job) {
                    mediaContinuation = null
                    if (foreground.get()) schedule(Request(media = true))
                }
            }
        }
    }

    /** Never overlap real filesystem mutations with reconciliation or old stale markers. */
    suspend fun <T> edit(
        affected: MutableSet<File>, publishedTrees: MutableSet<File> = linkedSetOf(), block: suspend () -> T
    ): T = withContext(Dispatchers.IO) {
        val interrupted = synchronized(admission) {
            editors.update { it + 1 }
            // Only the first waiting edit owns the interrupted observation.
            active.also { active = null }
        }
        try {
            interrupted?.job?.cancel()
            gate.withLock {
                currentCoroutineContext().ensureActive()
                if (!Volumes.granted(app)) throw SecurityException()
                try {
                    block()
                } finally {
                    // The mutation notification repairs affected parents. Never
                    // interpret File.exists()==false as a confirmed deletion of
                    // checkpoint evidence; the scanner owns committed retirement.
                    changed()
                }
            }
        } finally {
            synchronized(admission) { aggregator.endEdit() }
            editors.update { it - 1 }
            // Cancellation while waiting for the gate must not swallow an interrupted
            // observer scan. Only the observation is replayed, never the file operation.
            // A cold pass can now be interrupted before the first volume lookup.
            val mounted = _roots.value
            val mayResume = !mounted.isNullOrEmpty() || (mounted == null && interrupted != null)
            if (mayResume && Volumes.granted(app)) synchronized(admission) {
                val stopped = interrupted?.takeIf { it.owner === aggregator }?.request
                // Keep explicit trees and their shallow parents in one local pass:
                // a missing tree can retire its checkpoint only after a successful
                // parent listing. Neither set may escalate into a volume audit.
                if (affected.isNotEmpty() || publishedTrees.isNotEmpty()) schedule(Request(
                    directories = affected + publishedTrees + publishedTrees.mapNotNull { it.parentFile },
                    shallow = true,
                    publishedTrees = publishedTrees.toSet()
                ))
                afterMutation(emptySet(), stopped)?.let(::schedule)
            }
        }
    }

    private suspend fun reconcile(
        request: Request, owner: ReconcileQueue, edits: Long = owner.edits, backgroundOnly: Boolean = false
    ): Set<File> = try {
        run(request, owner, edits, backgroundOnly)
    } catch (_: SQLiteDatabaseCorruptException) {
        // Android has discarded a damaged private DB. Retry once with fresh volume
        // checks. Independent directory checkpoints cannot serve as a file index.
        currentCoroutineContext().ensureActive()
        _messages.tryEmit("本地索引损坏，正在重新核对文件。")
        if (request.isLocal) {
            // This recovery belongs to the damaged database, not the user's
            // local refresh. Recovery runs independently from the directory read.
            schedule(Request(Scope.VERIFY))
            emptySet()
        } else run(request.copy(scope = maxOf(Scope.VERIFY, request.scope)), owner, edits, backgroundOnly)
    }

    private suspend fun run(queued: Request, owner: ReconcileQueue, edits: Long, backgroundOnly: Boolean): Set<File> {
        val pass = ActivePass(currentCoroutineContext().job, queued, owner)
        while (true) {
            // A worker can already be queued ahead of a new edit. Yield the gate
            // before waiting for the last editor, retaining this unstarted request.
            editors.first { it == 0 }
            gate.withLock {
                if (backgroundOnly && foreground.get()) return emptySet()
                synchronized(admission) {
                    if (owner !== aggregator) return emptySet()
                    if (editors.value != 0) return@withLock
                    // The batch may already have drained when an edit replaced the file.
                    if (queued.closed.isNotEmpty() && edits != owner.edits) {
                        pass.request = queued.copy(closed = emptySet())
                    }
                    active = pass
                }
                try {
                    return scanLocked(pass.request, pass)
                } finally {
                    active = null
                }
            }
        }
    }

    private suspend fun scanLocked(queued: Request, pass: ActivePass): Set<File> {
        pass.job.ensureActive()
        if (!Volumes.granted(app)) {
            lostGrant()
            return emptySet()
        }
        val found = Volumes.list(app)
        pass.job.ensureActive()
        val mounted = found != _roots.value
        if (mounted) {
            resumePolicy.invalidate()
            _sourceLabels.value = emptyList()
            lastSourceLabels = -1L
        }
        index.setRoots(found.map { it.root }.toSet())
        _roots.value = found
        if (mounted) {
            extra = emptySet()
            initialized = false
            watch.stop()
            updateWatch()
        }
        if (found.isEmpty()) return emptySet()
        if (queued.isLocal) {
            // Never promote an explicit one-level refresh because a source rule
            // changed, another volume mounted, or a full index has not yet built.
            // All-volume initialization/verification remains its own request.
            try {
                val registryReady = prepareSourceRegistry(reload = false, refreshLabels = false)
                if (!registryReady) {
                    // A local listing can write previously unseen rows before
                    // ordinary initialization. Preserve the same durable-dirty
                    // source recovery guarantee without reclassifying the volume.
                    for (volume in found.filter { vol ->
                        queued.directories.any { Boundaries.within(it.path, vol.root) }
                    }) {
                        if (options.appliedSourceRegistry(volume.root) != null) {
                            options.invalidateAppliedSourceRegistry(volume.root)
                        }
                    }
                }
                val outcome = scanner.scan(found, queued, {}, ::changed,
                    registryReady, SourceRules.snapshot(), FileFacts.visibleAppLabelsSnapshot())
                _lastLocalScan.value = LocalScanAudit(localScanSequence.incrementAndGet(),
                    outcome.directoriesEnumerated, outcome.entriesEnumerated, outcome.files)
                val dirs = outcome.retry.take(256).toSet()
                verifyLater(dirs, queued.confirmations + 1, outcome.retryAt, shallow = true)
                return dirs
            } finally {
                changed()
            }
        }
        val request = if (queued.auditCheckpoints && queued.scope == Scope.FOREGROUND) {
            val now = SystemClock.elapsedRealtime()
            val recent = !mounted && !requireVerification &&
                (if (initialized && lastVerify >= 0L) recentVerification(lastVerify, now)
                else resumePolicy.recent(found) && found.all { index.isReady(it.root) })
            resumeRequest(queued, initialized, recent, lastAudit, now)
        } else queued
        val previousLabels = FileFacts.visibleAppLabelsSnapshot()
        val registryReady = prepareSourceRegistry(request.sourceRulesChanged, request.forceSourceRefresh)
        // Capture the effective revision before its rules. Any concurrent selector edit,
        // including an A -> B -> A transition, invalidates the completed checkpoint.
        val sourceRevision = SourceRules.classificationRevision()
        val sourceRules = SourceRules.snapshot()
        val appLabels = FileFacts.visibleAppLabelsSnapshot()
        val stamp = registryFingerprint.of(sourceRules, appLabels)
        val revisionChanged = appliedSourceRevision?.let { it != sourceRevision } == true
        val sourceRoots = if (registryReady) found.filter {
            request.forceSourceRefresh || revisionChanged || options.appliedSourceRegistry(it.root) != stamp
        } else emptyList()
        if (!registryReady) {
            // A newly observed file may receive only built-in attribution meanwhile.
            // Make every affected volume durable-dirty before ordinary scan writes.
            for (volume in found) {
                currentCoroutineContext().ensureActive()
                if (options.appliedSourceRegistry(volume.root) != null) {
                    options.invalidateAppliedSourceRegistry(volume.root)
                }
            }
        }
        if (request.sourceRulesChanged && !request.forceSourceRefresh && sourceRoots.isEmpty() &&
            initialized && !mounted && request.scope == Scope.EVENTS && request.directories.isEmpty() &&
            request.closed.isEmpty() && !request.media && !request.refreshWatches) {
            // The source registry's effective classification is unchanged. Do not
            // run even a hot-folder scan or recalculate index labels for presentation-only edits.
            return emptySet()
        }
        // Legacy package IDs sometimes need a fresh MediaStore hint. A damaged registry
        // must not cause a reset that discards the only surviving source observation.
        val requestedScope = if (!registryReady && request.scope == Scope.REBUILD) {
            _messages.tryEmit("来源规则暂不可读，已改为保留索引的核对；恢复后可重新构建。")
            Scope.REFRESH
        } else sourceRefreshScope(request, sourceRoots.isNotEmpty(),
            sourceRules.any { it.packageName.isNotBlank() }, previousLabels != appLabels)
        val effective = request.copy(scope = if (mounted) maxOf(Scope.VERIFY, requestedScope) else requestedScope)
        pass.request = effective
        pass.job.ensureActive()
        val visible = effective.scope >= Scope.VERIFY || (!initialized && !effective.auditCheckpoints) ||
            sourceRoots.isNotEmpty()
        if (visible) _progress.value = Progress("正在准备索引")
        try {
            if (sourceRoots.isNotEmpty()) {
                _progress.value = Progress("正在更新应用来源")
                var updated = 0L
                for (volume in sourceRoots) {
                    currentCoroutineContext().ensureActive()
                    if (!Volumes.granted(app)) throw SecurityException()
                    // Make the unfinished pass durable, including a forced retry with the same stamp.
                    options.invalidateAppliedSourceRegistry(volume.root)
                    updated += index.reclassifySources(volume.root, sourceRules, appLabels) {
                        Volumes.granted(app) && _roots.value.orEmpty().any { it.root == volume.root }
                    }
                }
                if (updated > 0) changed()
                if (request.sourceRulesChanged) _messages.tryEmit("已重新归类 $updated 项索引记录。")
            }
            val result = scanner.scan(found, effective, { if (visible) _progress.value = it }, ::changed,
                registryReady, sourceRules, appLabels)
            // Only the effective selector revision matters. Icon/order-only replacements
            // do not invalidate a scan, while real ABA changes or failed loads always do.
            if (registryReady && SourceRules.registryReadable() &&
                SourceRules.classificationRevision() == sourceRevision &&
                FileFacts.visibleAppLabelsSnapshot() === appLabels) {
                for (volume in sourceRoots) {
                    currentCoroutineContext().ensureActive()
                    if (!Volumes.granted(app)) throw SecurityException()
                    options.recordAppliedSourceRegistry(volume.root, stamp)
                }
                appliedSourceRevision = sourceRevision
            } else if (registryReady || SourceRules.registryReadable()) {
                for (volume in found) options.invalidateAppliedSourceRegistry(volume.root)
                // A corrupt value cannot be repaired by repeated scans. Only enqueue
                // an immediate retry if the store has become readable.
                if (SourceRules.registryReadable()) schedule(Request(sourceRulesChanged = true))
            }
            // Avoid a DISTINCT scan on every observer event for very large indexes. Loading
            // the initial/explicit/verification pass always updates the available labels.
            val clock = SystemClock.elapsedRealtime()
            if (lastSourceLabels < 0L || sourceRoots.isNotEmpty() ||
                effective.scope >= Scope.VERIFY || clock - lastSourceLabels >= 30_000L) {
                try {
                    val labels = index.sourceLabels()
                    if (Volumes.granted(app) && found == _roots.value) {
                        _sourceLabels.value = labels
                        lastSourceLabels = clock
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: android.database.sqlite.SQLiteException) {
                    // Optional filter suggestions must never interrupt a successful scan.
                }
            }
            if (effective.scope >= Scope.VERIFY || effective.auditCheckpoints) {
                currentCoroutineContext().ensureActive()
                if (!Volumes.granted(app)) throw SecurityException()
                if (found != _roots.value) throw CancellationException("存储卷已变化")
                lastAudit = SystemClock.elapsedRealtime()
                if (effective.scope >= Scope.VERIFY && result.skipped == 0) {
                    // lastAudit is an attempt timestamp, not a completed scan.
                    // A denied, unstable or unreadable path stays dirty and cannot
                    // renew the persisted complete-verification window.
                    lastVerify = lastAudit
                    requireVerification = false
                    resumePolicy.record(found, lastVerify)
                }
                initialized = true
            }
            if (result.watched.isNotEmpty()) {
                val next = (result.watched + extra).take(48).toSet()
                if (next != extra) {
                    extra = next
                    updateWatch()
                }
            }
            val dirs = result.retry.take(256).toSet()
            if (result.mediaPending) continueMediaLater()
            // One bounded completion timer serves every observer burst.
            verifyLater(dirs, request.confirmations + 1, result.retryAt, effective.shallow)
            if (request.scope >= Scope.REFRESH) {
                val note = if (result.skipped > 0) "，${result.skipped} 个位置待再次确认" else ""
                _messages.tryEmit("已核对 ${result.files} 项$note")
            }
            return dirs
        } finally {
            _progress.value = null
            changed()
        }
    }

    suspend fun deferred() = withContext(Dispatchers.IO) {
        val owner = aggregator
        if (!foreground.get() && Volumes.granted(app)) {
            // Use the output of this pass only. A parallel foreground scan must not
            // replace a worker's set of directories awaiting confirmation.
            val dirs = reconcile(Request(Scope.VERIFY, media = true), owner, backgroundOnly = true)
            if (dirs.isNotEmpty() && !foreground.get()) {
                delay(1450)
                reconcile(Request(directories = dirs), owner, backgroundOnly = true)
            }
        }
        Unit
    }
}

/** Actual scanner IO counters, no filenames, only for scoped verification. */
internal data class LocalScanAudit(val sequence: Long, val directories: Int, val entries: Long, val indexed: Long)

/** The explicit local lane and independently triggered maintenance lane never merge. */
internal class ReconcileQueue {
    private val local = EventBatch()
    private val background = EventBatch()
    @Volatile var edits = 0L
        private set

    // A close is a pathname hint. Keep the actual observer parent and every
    // other pending event, but require fresh stability evidence across edits.
    fun endEdit() {
        local.clearClosures()
        background.clearClosures()
        edits++
    }

    fun add(request: Request) = if (request.isLocal) local.add(request) else background.add(request)
    fun hasPending() = local.batchDelay() != null || background.batchDelay() != null
    suspend fun next(): Request? = local.drain() ?: background.next()
    fun drain(): Request? = local.drain() ?: background.drain()
    fun clear() { local.clear(); background.clear() }
}

internal class EventBatch(private val burstMillis: Long = 250L) {
    private val directories = LinkedHashSet<File>()
    private val publishedTrees = LinkedHashSet<File>()
    private val closures = LinkedHashSet<String>()
    private var scope = Scope.EVENTS
    private var media = false
    private var queued = false
    private var confirmations = 0
    private var confirming = false
    private var refreshWatches = false
    private var sourceRulesChanged = false
    private var forceSourceRefresh = false
    private var auditCheckpoints = false
    private var shallow = false
    private var waiting: CompletableDeferred<Unit>? = null

    @Synchronized fun add(request: Request) {
        confirmations = if (queued) minOf(confirmations, request.confirmations) else request.confirmations
        confirming = confirming || request.confirmations > 0
        shallow = (!queued || shallow) && request.shallow
        queued = true
        scope = maxOf(scope, request.scope)
        media = media || request.media
        refreshWatches = refreshWatches || request.refreshWatches
        sourceRulesChanged = sourceRulesChanged || request.sourceRulesChanged
        forceSourceRefresh = forceSourceRefresh || request.forceSourceRefresh
        auditCheckpoints = auditCheckpoints || request.auditCheckpoints
        publishedTrees.addAll(request.publishedTrees)
        for (path in request.invalidated) {
            closures.remove(path)
            if (request.refreshWatches) closures.removeAll { it.startsWith("$path/") }
        }
        for (dir in request.directories) {
            // The local queue must not promote to VERIFY; the caller's
            // explicit child-only observations remain child-only.
            if (directories.size >= 160 && !shallow) {
                scope = maxOf(scope, Scope.VERIFY)
                break
            }
            directories.add(dir)
        }
        for (path in request.closed) {
            if (closures.size >= 2048) break
            closures.add(path)
        }
        if (urgent()) waiting?.complete(Unit)
    }

    @Synchronized fun urgent(): Boolean = confirming || scope >= Scope.FOREGROUND || sourceRulesChanged || forceSourceRefresh || shallow
    // A conflated token can outlive a batch. Do not wait on an empty queue, or
    // append the ordinary 250 ms burst window to an already due confirmation.
    @Synchronized fun batchDelay(): Long? = if (!queued) null else if (urgent()) URGENT_MS else burstMillis

    /** An already due confirmation can arrive while the single consumer is
     * coalescing ordinary events. Keep the original deadline as the upper bound. */
    suspend fun next(): Request? {
        val signal = CompletableDeferred<Unit>()
        val window = synchronized(this) {
            val wait = batchDelay() ?: return null
            waiting = signal
            wait
        }
        try {
            if (window == URGENT_MS) delay(window)
            else withTimeoutOrNull(window) {
                signal.await()
                delay(URGENT_MS)
            }
            currentCoroutineContext().ensureActive()
            // A clear followed by a new notification starts a different batch.
            return synchronized(this) { if (waiting === signal) drain() else null }
        } finally {
            synchronized(this) { if (waiting === signal) waiting = null }
        }
    }

    @Synchronized fun drain(): Request? {
        if (!queued) return null
        val next = Request(scope, directories.toSet(), closures.toSet(), media, confirmations,
            refreshWatches = refreshWatches, sourceRulesChanged = sourceRulesChanged, forceSourceRefresh = forceSourceRefresh,
            auditCheckpoints = auditCheckpoints, shallow = shallow, publishedTrees = publishedTrees.toSet())
        clear()
        return next
    }

    @Synchronized fun clearClosures() = closures.clear()

    @Synchronized fun clear() {
        directories.clear()
        publishedTrees.clear()
        closures.clear()
        media = false
        confirming = false
        refreshWatches = false
        sourceRulesChanged = false
        forceSourceRefresh = false
        auditCheckpoints = false
        shallow = false
        scope = Scope.EVENTS
        queued = false
        val stale = waiting
        waiting = null
        stale?.complete(Unit)
    }

    private companion object {
        const val URGENT_MS = 15L
    }
}

/** Upgrade a changed package registry to a fresh metadata scan; never rebuild the index. */
internal fun sourceRefreshScope(
    request: Request, changed: Boolean, hasPackageRules: Boolean, appLabelsChanged: Boolean
): Scope = if ((changed || request.forceSourceRefresh) && (hasPackageRules || appLabelsChanged)) {
    maxOf(Scope.REFRESH, request.scope)
} else request.scope

/** Length-prefix inputs before hashing to avoid collisions between adjacent field boundaries. */
internal fun sourceRegistryStamp(rules: List<SourceRule>, labels: Map<String, String>): String {
    val hash = MessageDigest.getInstance("SHA-256")
    fun field(value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        hash.update(ByteBuffer.allocate(4).putInt(bytes.size).array())
        hash.update(bytes)
    }
    field("source-registry-v2")
    val selectors = sourceClassificationKey(rules)
    field(selectors.size.toString())
    for (selector in selectors) {
        field(selector.type)
        field(selector.selector)
        field(selector.label)
    }
    field(labels.size.toString())
    for ((packageName, label) in labels.toSortedMap()) {
        field(packageName)
        field(label)
    }
    return hash.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
