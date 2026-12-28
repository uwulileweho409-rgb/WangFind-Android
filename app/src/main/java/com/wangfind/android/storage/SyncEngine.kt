package com.wangfind.android.storage

import android.content.Context
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteFullException
import android.os.SystemClock
import com.wangfind.android.index.FileIndex
import com.wangfind.android.model.Progress
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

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
    private val aggregator = EventBatch()
    private val foreground = AtomicBoolean(false)
    private val visibilityRevision = AtomicLong()
    private val watch = ForegroundWatch(app, { if (foreground.get()) schedule(it) }) {
        if (foreground.get()) updateForeground()
    }
    private val _progress = MutableStateFlow<Progress?>(null)
    val progress = _progress.asStateFlow()
    private val _roots = MutableStateFlow<List<Volume>?>(null)
    val roots = _roots.asStateFlow()
    // StateFlow can conflate revoked -> restored into the same list of roots.
    private val _validation = MutableStateFlow(0L)
    internal val validation = _validation.asStateFlow()
    private val _revision = MutableStateFlow(0L)
    val revision = _revision.asStateFlow()
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 12)
    val messages = _messages.asSharedFlow()
    @Volatile private var active: Job? = null
    @Volatile private var current: File? = null
    @Volatile private var extra: Set<File> = emptySet()
    @Volatile private var lastVerify = -1L
    @Volatile private var initialized = false
    private var delayed: Job? = null
    private var delayedAt = Long.MAX_VALUE
    private val confirmationBatch = EventBatch()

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
                delay(aggregator.batchDelay() ?: continue)
                val request = aggregator.drain() ?: continue
                val child = launch {
                    try {
                        reconcile(request)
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
            }
        }
    }

    private fun changed() {
        _revision.update { it + 1 }
    }

    private fun schedule(request: Request) {
        aggregator.add(request)
        signals.trySend(Unit)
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
                val found = Volumes.list(app)
                if (revision != visibilityRevision.get() || !foreground.get()) return@launch
                if (!Volumes.granted(app)) {
                    lostGrant()
                    return@launch
                }
                if (found != _roots.value) {
                    active?.cancel()
                    index.setRoots(found.map { it.root }.toSet())
                    _roots.value = found
                    initialized = false
                    extra = emptySet()
                    watch.stop()
                }
                _validation.update { it + 1 }
                if (found.isEmpty()) return@launch
                updateWatch()
                val now = SystemClock.elapsedRealtime()
                val verify = !initialized || now - lastVerify >= 5 * 60_000L
                schedule(Request(if (verify) Scope.VERIFY else Scope.FOREGROUND))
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
        active?.takeIf { it != currentCoroutineContext().job }?.cancel()
        index.setRoots(emptySet())
        _roots.value = emptyList()
        current = null
        extra = emptySet()
        initialized = false
        aggregator.clear()
        stopConfirmations()
        watch.stop()
        changed()
    }

    internal fun mediaPublished(folders: Set<File>) {
        if (folders.isNotEmpty() && Volumes.granted(app)) schedule(Request(directories = folders))
    }

    fun currentFolder(folder: File?) {
        if (current == folder) return
        current = folder
        scope.launch(Dispatchers.IO) {
            updateWatch()
            if (folder != null && foreground.get()) schedule(Request(directories = setOf(folder)))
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

    fun refresh(rebuild: Boolean = false) {
        if (rebuild) cancel()
        schedule(Request(if (rebuild) Scope.REBUILD else Scope.REFRESH))
    }

    fun cancel() {
        aggregator.clear()
        active?.cancel()
        stopConfirmations()
    }

    @Synchronized private fun stopConfirmations() {
        delayed?.cancel()
        delayed = null
        delayedAt = Long.MAX_VALUE
        confirmationBatch.clear()
    }

    @Synchronized private fun verifyLater(dirs: Set<File>, round: Int, dueAt: Long) {
        if (!foreground.get() || dirs.isEmpty() || round > 3) return
        confirmationBatch.add(Request(directories = dirs, confirmations = round))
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
                    val next = confirmationBatch.drain()
                    if (foreground.get() && next != null) schedule(next)
                }
            }
        }
    }

    /** Never overlap real filesystem mutations with reconciliation or old stale markers. */
    suspend fun <T> edit(affected: MutableSet<File>, block: suspend () -> T): T = withContext(Dispatchers.IO) {
        active?.cancel()
        gate.withLock {
            currentCoroutineContext().ensureActive()
            if (!Volumes.granted(app)) throw SecurityException()
            try {
                block()
            } finally {
                for (f in affected) {
                    if (f.path !in _roots.value.orEmpty().map { it.root } && !f.exists()) {
                        runCatching { book.forget(f.path) }
                    }
                }
                changed()
                schedule(Request(Scope.FOREGROUND, affected.toSet()))
            }
        }
    }

    private suspend fun reconcile(request: Request): Set<File> = try {
        run(request)
    } catch (_: SQLiteDatabaseCorruptException) {
        // Android has discarded a damaged private DB. Retry once with fresh volume
        // checks. Independent directory checkpoints cannot serve as a file index.
        currentCoroutineContext().ensureActive()
        _messages.tryEmit("本地索引损坏，正在重新核对文件。")
        run(request.copy(scope = maxOf(Scope.VERIFY, request.scope)))
    }

    private suspend fun run(request: Request): Set<File> = gate.withLock {
        if (!Volumes.granted(app)) {
            lostGrant()
            return@withLock emptySet()
        }
        val found = Volumes.list(app)
        val mounted = found != _roots.value
        index.setRoots(found.map { it.root }.toSet())
        _roots.value = found
        if (mounted) {
            extra = emptySet()
            initialized = false
            watch.stop()
            updateWatch()
        }
        if (found.isEmpty()) return@withLock emptySet()
        val effective = if (mounted && request.scope < Scope.VERIFY) request.copy(scope = Scope.VERIFY) else request
        active = currentCoroutineContext().job
        val visible = effective.scope >= Scope.VERIFY || !initialized
        if (visible) _progress.value = Progress("正在准备索引")
        try {
            val result = scanner.scan(found, effective, { if (visible) _progress.value = it }, ::changed)
            if (effective.scope >= Scope.VERIFY) {
                initialized = true
                lastVerify = SystemClock.elapsedRealtime()
            }
            if (result.watched.isNotEmpty()) {
                val next = (result.watched + extra).take(48).toSet()
                if (next != extra) {
                    extra = next
                    updateWatch()
                }
            }
            val dirs = result.retry.take(256).toSet()
            // One bounded completion timer serves every observer burst.
            verifyLater(dirs, request.confirmations + 1, result.retryAt)
            if (request.scope >= Scope.REFRESH) {
                val note = if (result.skipped > 0) "，${result.skipped} 个位置待再次确认" else ""
                _messages.tryEmit("已核对 ${result.files} 项$note")
            }
            dirs
        } finally {
            active = null
            _progress.value = null
            changed()
        }
    }

    suspend fun deferred() = withContext(Dispatchers.IO) {
        if (!foreground.get() && Volumes.granted(app)) {
            // Use the output of this pass only. A parallel foreground scan must not
            // replace a worker's set of directories awaiting confirmation.
            val dirs = reconcile(Request(Scope.VERIFY, media = true))
            if (dirs.isNotEmpty() && !foreground.get()) {
                delay(1450)
                reconcile(Request(directories = dirs))
            }
        }
        Unit
    }
}

internal class EventBatch {
    private val directories = LinkedHashSet<File>()
    private val closures = LinkedHashSet<String>()
    private var scope = Scope.EVENTS
    private var media = false
    private var queued = false
    private var confirmations = 0
    private var confirming = false
    private var refreshWatches = false

    @Synchronized fun add(request: Request) {
        confirmations = if (queued) minOf(confirmations, request.confirmations) else request.confirmations
        confirming = confirming || request.confirmations > 0
        queued = true
        scope = maxOf(scope, request.scope)
        media = media || request.media
        refreshWatches = refreshWatches || request.refreshWatches
        for (path in request.invalidated) {
            closures.remove(path)
            if (request.refreshWatches) closures.removeAll { it.startsWith("$path/") }
        }
        for (dir in request.directories) {
            if (directories.size >= 160) {
                scope = maxOf(scope, Scope.VERIFY)
                break
            }
            directories.add(dir)
        }
        for (path in request.closed) {
            if (closures.size >= 2048) break
            closures.add(path)
        }
    }

    @Synchronized fun urgent(): Boolean = confirming || scope >= Scope.FOREGROUND
    // A conflated token can outlive a batch. Do not wait on an empty queue, or
    // append the ordinary 250 ms burst window to an already due confirmation.
    @Synchronized fun batchDelay(): Long? = if (!queued) null else if (urgent()) 15L else 250L
    @Synchronized fun drain(): Request? {
        if (!queued) return null
        val next = Request(scope, directories.toSet(), closures.toSet(), media, confirmations,
            refreshWatches = refreshWatches)
        clear()
        return next
    }

    @Synchronized fun clear() {
        directories.clear()
        closures.clear()
        media = false
        confirming = false
        refreshWatches = false
        scope = Scope.EVENTS
        queued = false
    }
}
