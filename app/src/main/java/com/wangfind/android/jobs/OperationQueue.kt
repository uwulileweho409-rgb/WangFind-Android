package com.wangfind.android.jobs

import android.net.Uri
import android.provider.OpenableColumns
import android.os.SystemClock
import android.system.ErrnoException
import android.system.OsConstants
import com.wangfind.android.WangFind
import com.wangfind.android.sameActionTarget
import com.wangfind.android.model.DirectoryTarget
import com.wangfind.android.model.Entry
import com.wangfind.android.model.mayPurge
import com.wangfind.android.model.Op
import com.wangfind.android.model.Progress
import com.wangfind.android.ops.ArchiveRuleException
import com.wangfind.android.ops.FileOps
import com.wangfind.android.ops.PublishedMoveCancellation
import com.wangfind.android.ops.PublishedMoveException
import com.wangfind.android.ops.TrashEntry
import com.wangfind.android.ops.VerificationProgress
import com.wangfind.android.ops.matches
import com.wangfind.android.storage.Boundaries
import com.wangfind.android.storage.Browser
import com.wangfind.android.storage.IgnoreRules
import com.wangfind.android.storage.MediaPublisher
import com.wangfind.android.storage.StaleEntry
import com.wangfind.android.storage.Volume
import com.wangfind.android.storage.Volumes
import com.wangfind.android.storage.purgeFileChangeTime
import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

internal sealed interface Command {
    val title: String
    data class Create(
        val parent: File, val name: String, val directory: Boolean, val displayedTarget: DirectoryTarget? = null
    ) : Command {
        override val title = if (directory) "新建文件夹" else "新建文件"
    }
    data class Incoming(val parent: File, val uri: Uri, val destinationScope: MutationScope? = null) : Command {
        override val title = "导入文件"
    }
    data class Files(
        val op: Op, val entries: List<Entry>, val name: String = "", val destination: File? = null,
        val destinationScope: MutationScope? = null,
        val selection: Deferred<MutationScope>? = null,
        val displayedTarget: DirectoryTarget? = null
    ) : Command {
        override val title = when (op) {
            Op.COPY -> "复制"
            Op.CUT -> "移动"
            Op.TRASH -> "移入回收站"
            Op.RESTORE -> "还原"
            Op.PURGE -> "永久删除"
            Op.RENAME -> "重命名"
            Op.BATCH_RENAME -> "批量重命名"
            Op.ZIP -> "压缩"
            Op.UNZIP -> "解压"
            Op.SIZE -> "计算占用"
            else -> throw IllegalArgumentException("不支持此操作")
        }
    }
}

/**
 * A stale selection is only an index hint. Never capture a new source identity, replay
 * the operation, or treat a restore/purge receipt ID as a filesystem path. Check the
 * parent, since even a source which just disappeared needs its old row reconciled.
 */
internal fun staleSourceParents(command: Command, completed: Int, roots: List<Volume>): Set<File> {
    if (roots.isEmpty() || command !is Command.Files || command.op == Op.PURGE || command.op == Op.RESTORE ||
        completed !in command.entries.indices) return emptySet()
    val parents = linkedSetOf<File>()
    val limit = completed + minOf(32, command.entries.size - completed)
    for (i in completed until limit) {
        val entry = command.entries[i]
        val file = File(entry.path)
        if (!file.isAbsolute || file.path != entry.path || '\u0000' in entry.path ||
            file.name == "." || file.name == "..") continue
        val parent = file.parentFile ?: continue
        if (parent in parents) continue
        val volume = roots.firstOrNull { Boundaries.within(parent.path, it.root) } ?: continue
        if (entry.root.isNotEmpty() && entry.root != volume.root || Boundaries.skipChild(volume, file)) continue
        try {
            if (!Boundaries.checked(parent, roots).isDirectory || Files.isSymbolicLink(file.toPath())) continue
            parents.add(parent)
            if (parents.size == 8) break
        } catch (_: IOException) {
            // Missing parent. The next ordinary volume audit can repair its subtree.
        } catch (_: SecurityException) {
            // No read or scheduling outside the authorized roots.
        } catch (_: IllegalArgumentException) {
            // An unrepresentable path is never a reason to widen the scan.
        }
    }
    return parents
}

internal data class QueueRow(val id: Long, val title: String, val status: String, val running: Boolean)
internal data class RetryTicket(val id: Long, val command: Command.Files, val firstName: String? = null)
// Value equality would let StateFlow conflate two different prompts with identical
// filenames. Each instance is an action token for exactly one waiting operation.
internal class Collision(val title: String, val name: String, val canRename: Boolean, val canSkip: Boolean)
internal class OpResult(
    val message: String, val recover: List<Entry> = emptyList(),
    val location: File? = null, val size: Long? = null, val failed: Boolean = false,
    /** Successful file operations already sent exact parent/receipt notifications. */
    val listingNotified: Boolean = false
)

/** An advisory UI event, never a permission to touch the filesystem or retry the operation.
 * The original Entry preserves the evidence displayed at confirmation time. Directory
 * paths are hints for a fresh direct read, not permission to infer deletions by filename.
 */
internal data class CommittedMutation(
    val op: Op, val removed: Entry?, val added: Entry?, val parents: Set<File>,
    val grantGeneration: Long, internal val accessGeneration: Long, val movedTo: String? = null
)

private class Ticket(
    val id: Long, val command: Command, val scope: Deferred<MutationScope>,
    val access: Long, val grantGeneration: Long
) {
    @Volatile var cancelled = false
    @Volatile var job: Job? = null
    var nextName: String? = null
    // A purge commits at unlink, before the last progress callback for this same item.
    var currentItem = 1
    var completed = 0
    var skipped = 0
    var published: File? = null
    var size: Long? = null
    var crossVolume = false
    var indexRepairPending = false
    var shortcutsPending = false
    val recover = mutableListOf<Entry>()
}

/**
 * One writer, immutable selection snapshots and no automatic replay after process death.
 * A retry resumes at the first unfinished entry, never at an already successful delete.
 */
internal class OperationQueue(private val app: WangFind) {
    private val media = MediaPublisher(app, app.processScope) { app.sync.mediaPublished(it) }
    private val channel = Channel<Ticket>(capacity = 64)
    private val serial = AtomicLong()
    private val generation = AtomicLong()
    private val tickets = java.util.concurrent.ConcurrentHashMap<Long, Ticket>()
    private val _rows = MutableStateFlow<List<QueueRow>>(emptyList())
    val rows = _rows.asStateFlow()
    private val _progress = MutableStateFlow<Progress?>(null)
    val progress = _progress.asStateFlow()
    private val _collision = MutableStateFlow<Collision?>(null)
    val collision = _collision.asStateFlow()
    private val _results = MutableSharedFlow<OpResult>(extraBufferCapacity = 24)
    val results = _results.asSharedFlow()
    // A physical mutation must not wait for a screen, index write or cancellable emit.
    // Active models all receive commits; new models obtain fresh native listings.
    private val _commits = MutableSharedFlow<CommittedMutation>(extraBufferCapacity = Int.MAX_VALUE)
    val commits = _commits.asSharedFlow()
    private val _retry = MutableStateFlow<RetryTicket?>(null)
    val retry = _retry.asStateFlow()
    @Volatile private var decision: CompletableDeferred<String?>? = null

    init {
        app.processScope.launch {
            for (item in channel) {
                if (item.cancelled) {
                    finish(item, "已取消")
                    continue
                }
                val child = launch { execute(item) }
                item.job = child
                if (item.cancelled) child.cancel()
                child.join()
                if (item.cancelled && tickets.containsKey(item.id)) finish(item, "已取消")
            }
        }
    }

    /** A fresh grant must never resume an earlier confirmation or delayed retry. */
    @Synchronized
    fun invalidateAccess() {
        generation.incrementAndGet()
        media.invalidateAccess()
        _retry.value = null
        _collision.value = null
        decision?.cancel()
        for (item in tickets.values) {
            item.cancelled = true
            item.scope.cancel()
            item.job?.cancel()
        }
    }

    @Synchronized
    fun submit(command: Command): Boolean = enqueue(command, null)

    // Called under submit/retryLast's lock. Only the first unfinished item owns
    // a resolved conflict name. Publication and skipping consume that decision.
    private fun enqueue(command: Command, firstName: String?): Boolean {
        val frozen = command.freezeSelection()
        val guard = app.processScope.async {
            val existing = when (frozen) {
                is Command.Files -> frozen.destinationScope
                is Command.Incoming -> frozen.destinationScope
                is Command.Create -> null
            }
            existing ?: run {
                val selection = (frozen as? Command.Files)?.selection?.await()
                MutationScope.capture(frozen, Volumes.list(app), selection)
            }
        }
        val item = Ticket(serial.incrementAndGet(), frozen, guard, generation.get(),
            app.storageGrants.generation.value)
        item.nextName = firstName
        tickets[item.id] = item
        _rows.update { listOf(QueueRow(item.id, command.title, "等待中", true)) + it }
        if (channel.trySend(item).isSuccess) return true
        finish(item, "队列已满")
        return false
    }

    /** A callback belongs to the failure on screen, even if a later ticket has the same title. */
    @Synchronized
    fun retryLast(id: Long) {
        val shown = _retry.value ?: return
        if (shown.id != id) return
        _retry.value = null
        if (!enqueue(shown.command, shown.firstName)) _retry.value = shown
    }

    fun cancel(id: Long) {
        val item = tickets[id]
        if (item != null) {
            item.cancelled = true
            item.job?.cancel()
            if (tickets.containsKey(item.id)) update(item, "正在停止")
        }
    }

    fun clearCompleted() = _rows.update { rows -> rows.filter { it.running } }

    @Synchronized
    fun resolve(shown: Collision?, name: String?): Boolean {
        if (shown == null || _collision.value !== shown) return false
        return decision?.complete(name) == true
    }

    private fun update(item: Ticket, note: String) {
        _rows.update { list -> list.map { if (it.id == item.id && it.running) it.copy(status = note) else it } }
    }

    private fun finish(item: Ticket, note: String) {
        tickets.remove(item.id)
        item.scope.cancel()
        _rows.update { list ->
            val next = list.map { if (it.id == item.id) it.copy(status = note, running = false) else it }
            next.filter { it.running } + next.filterNot { it.running }.take(25)
        }
    }

    private suspend fun collision(item: Ticket, name: String, rename: Boolean, skip: Boolean): String? {
        val answer = CompletableDeferred<String?>()
        synchronized(this) {
            if (item.cancelled || item.access != generation.get()) throw CancellationException()
            decision = answer
            _collision.value = Collision(item.command.title, name, rename, skip)
        }
        update(item, "等待处理同名项目")
        return try {
            answer.await()
        } finally {
            synchronized(this) {
                if (decision === answer) {
                    decision = null
                    _collision.value = null
                }
            }
        }
    }

    private suspend fun execute(item: Ticket) {
        val command = item.command
        val total = if (command is Command.Files) command.entries.size else 1
        val current = currentCoroutineContext().job
        var tick = 0L
        _progress.value = Progress(command.title, "准备中", ticketId = item.id)
        update(item, "执行中")
        var validated: MutationScope? = null
        try {
            val guard = item.scope.await()
            val mediaSession = media.access
            if (item.cancelled || item.access != generation.get()) throw CancellationException()
            val roots = Volumes.list(app)
            guard.verify(roots, command.outputFolder)
            validated = guard
            if (roots.isEmpty()) throw SecurityException()
            val meter = VerificationProgress { p ->
                val now = SystemClock.elapsedRealtime()
                if (now - tick >= 100) {
                    tick = now
                    val counts = "${item.currentItem} / $total · ${p.files} 项"
                    // Erasing a verified payload writes no bytes. Do not replace
                    // the verification readout with a misleading transfer of 0 B.
                    val info = if (command is Command.Files && command.op == Op.PURGE) counts
                        else "$counts · ${formatBytes(p.bytes)}"
                    _progress.value = Progress(command.title, info, ticketId = item.id)
                    update(item, info)
                }
            }
            val ops = FileOps(
                roots.map { it.dir }, File(app.filesDir, "recovery"),
                progress = meter,
                cancelled = { !current.isActive || item.cancelled || item.access != generation.get() ||
                    item.grantGeneration != app.storageGrants.generation.value }
            ).onSourceTreeCheck(guard::verifySourceTree).onCommitCheck {
                if (!Volumes.granted(app) || item.access != generation.get() ||
                    item.grantGeneration != app.storageGrants.generation.value) throw SecurityException()
            }.onPublished { file, attrs ->
                if (!item.cancelled && item.access == generation.get()) {
                    media.published(file, attrs, roots, mediaSession)
                }
            }
            if (command is Command.Files && command.op == Op.SIZE) {
                val entry = command.entries.single()
                val selection = listOf(entry)
                prepareSources(item, selection, roots, guard)
                val file = verifiedSources(item, selection, Volumes.list(app), guard, current).single()
                item.size = ops.size(file)
                item.completed = 1
            } else {
                retryOnConflict(
                    attempt = {
                        val affected = linkedSetOf<File>()
                        val changedTrees = linkedSetOf<File>()
                        app.sync.edit(affected, changedTrees) {
                            // A mount, volume ID or directory can change while the prompt is open.
                            guard.verify(Volumes.list(app))
                            when (command) {
                                is Command.Create -> {
                                    Boundaries.checked(command.parent, roots)
                                    affected.add(command.parent)
                                    item.published = ops.publishLocked(item, command.name) { name, mounted ->
                                        guard.verifyTarget(command.parent, mounted)
                                        ops.create(command.parent, name, command.directory)
                                    }
                                }
                                is Command.Incoming -> {
                                    Boundaries.checked(command.parent, roots)
                                    affected.add(command.parent)
                                    val (name, expectedSize) = incomingMetadata(command.uri)
                                    if (item.cancelled || item.access != generation.get()) throw CancellationException()
                                    // Keep provider open outside the writer. importDocument binds
                                    // the destination inside it before staging and after close.
                                    currentCoroutineContext().ensureActive()
                                    item.published = publish(item, name) { next, mounted ->
                                        guard.verifyTarget(command.parent, mounted)
                                        val input = app.contentResolver.openInputStream(command.uri)
                                            ?: throw IOException("无法读取选中的文档")
                                        ops.importDocument(input, command.parent, next, expectedSize) {
                                            if (!current.isActive || item.cancelled || item.access != generation.get()) {
                                                throw CancellationException()
                                            }
                                            guard.verifyTarget(command.parent, Volumes.list(app))
                                        }
                                    }
                                }
                                is Command.Files -> coroutineScope {
                                    // This observer ends before the next conflict prompt, retry or
                                    // ticket. A short operation never produces a progress flash.
                                    val observer = launch { showVerification(item, meter) }
                                    try {
                                        mutate(item, command, roots, ops, affected, changedTrees, guard)
                                    } finally {
                                        observer.cancel()
                                    }
                                }
                            }
                        }
                    },
                    decide = { problem ->
                        // A conflict can pause the entire batch. The current folder has
                        // already supplied its inventory. Bind just the other selected
                        // folders once, before yielding to the user. No content reads.
                        if (command is Command.Files && problem.skip &&
                            command.op in setOf(Op.RESTORE, Op.COPY, Op.CUT)) {
                            for (i in item.completed + 1 until command.entries.size) {
                                val later = command.entries[i]
                                if (later.dir) guard.rememberTree(later.path) {
                                    if (!Volumes.granted(app)) throw SecurityException()
                                    if (command.op == Op.RESTORE) ops.restoreMetadata(later.path, later.trashPayload)
                                    else {
                                        guard.verifySource(later, roots)
                                        ops.sourceMetadata(Browser.verified(later, roots))
                                    }
                                }
                            }
                        }
                        collision(item, problem.name, problem.rename, problem.skip)
                    },
                    skip = { item.skipped++; item.completed++; item.nextName = null },
                    rename = { item.nextName = it }
                )
            }
            val verb = command.title
            val count = if (total > 1) " · $total 项" else ""
            val msg = when {
                item.skipped > 0 -> "$verb 已完成，跳过 ${item.skipped} 项"
                item.crossVolume -> "移动完成，原卷副本保存在回收站"
                else -> "$verb 完成$count"
            } + (if (item.indexRepairPending) "，搜索索引待局部核对" else "") +
                (if (item.shortcutsPending) "，收藏和最近记录未能同步" else "")
            finish(item, msg)
            publishResult(item, OpResult(msg, item.recover.toList(), item.published, item.size,
                listingNotified = command is Command.Files))
        } catch (published: PublishedMoveCancellation) {
            reportIncompleteMove(item, published, published.destination)
        } catch (published: PublishedMoveException) {
            reportIncompleteMove(item, published, published.destination)
        } catch (cancelled: CancellationException) {
            // Cancellation can arrive after part of a permanent purge has committed.
            // Never imply that those files, or a partial folder, will be recoverable.
            val purge = command is Command.Files && command.op == Op.PURGE
            val message = if (purge) "永久删除已停止，已删除的内容无法恢复。请核对回收站。"
                else "已停止，已完成的项目将保留"
            finish(item, if (purge) message else "已停止")
            publishResult(item, OpResult(message, item.recover.toList()))
        } catch (failure: Exception) {
            val purge = command is Command.Files && command.op == Op.PURGE
            val message = buildString {
                if (total > 1 && item.completed > 0) {
                    append("已完成 ${item.completed - item.skipped}/$total 项")
                    if (item.skipped > 0) append("，跳过 ${item.skipped} 项")
                    append("。")
                }
                append(errorText(failure))
                if (purge) append("。如已有内容被永久删除，将无法恢复，请核对回收站。")
            }
            val changed = failure is StaleEntry || failure is java.nio.file.NoSuchFileException ||
                failure is ErrnoException && failure.errno == OsConstants.ENOENT
            if (changed && current.isActive && !item.cancelled &&
                item.access == generation.get() && Volumes.granted(app)) {
                val folders = staleSourceParents(command, item.completed, app.sync.roots.value.orEmpty())
                if (folders.isNotEmpty() && !item.cancelled && item.access == generation.get()) {
                    app.sync.refreshDirectories(folders)
                }
            }
            // A temporarily missing source can reappear. Retry only against the
            // same captured scope and original entries, never against a replacement.
            if (validated != null && failure !is StaleEntry && failure !is SecurityException &&
                command is Command.Files &&
                command.op in setOf(Op.COPY, Op.CUT, Op.RESTORE, Op.ZIP, Op.UNZIP, Op.SIZE)) {
                val remaining = command.entries.drop(item.completed)
                val bound = validated.mayRetry(command.op, remaining)
                synchronized(this) {
                    if (bound && remaining.isNotEmpty() && !item.cancelled && generation.get() == item.access) {
                        _retry.value = RetryTicket(item.id,
                            command.copy(entries = remaining, destinationScope = validated),
                            item.nextName.takeIf { item.currentItem == item.completed + 1 })
                    }
                }
            }
            finish(item, message)
            publishResult(item, OpResult(message, item.recover.toList(), failed = true))
        } finally {
            _progress.value = null
        }
    }

    private suspend fun showVerification(item: Ticket, meter: VerificationProgress) {
        var previous = 0L
        while (currentCoroutineContext().isActive) {
            delay(200)
            val bytes = meter.bytesRead
            if (!meter.reading || bytes == previous) continue
            previous = bytes
            // Counts reads, including repeated verification and whole-batch preflight.
            // A fraction based on file size could exceed 100%.
            val detail = "正在校验 · 累计读取 ${formatBytes(bytes)}"
            if (item.cancelled || item.access != generation.get() || !meter.reading) continue
            _progress.value = Progress(item.command.title, detail, ticketId = item.id)
            update(item, detail)
        }
    }

    fun isCurrentCommit(event: CommittedMutation): Boolean =
        event.accessGeneration == generation.get() &&
            event.grantGeneration == app.storageGrants.generation.value

    @Synchronized
    private fun publishCommit(
        item: Ticket, op: Op, removed: Entry? = null, added: Entry? = null,
        parents: Set<File> = emptySet(), movedTo: File? = null
    ) {
        // Cancellation after unlink does not invalidate a physical success. Grant
        // changes do; old screen events must never cross an authorization session.
        val event = CommittedMutation(op, removed, added, parents.toSet(),
            item.grantGeneration, item.access, movedTo?.path?.takeIf { removed?.dir == true })
        if (isCurrentCommit(event)) _commits.tryEmit(event)
    }

    @Synchronized
    private fun publishResult(item: Ticket, result: OpResult) {
        if (generation.get() == item.access && item.grantGeneration == app.storageGrants.generation.value) {
            _results.tryEmit(result)
        }
    }

    /** Publication already succeeded, so a rename prompt or retry could duplicate the user's data. */
    private fun reportIncompleteMove(item: Ticket, error: Exception, destination: File) {
        val note = error.message ?: "目标曾写入，请核对原位置、目标和回收站。"
        finish(item, note)
        publishResult(item, OpResult(note, item.recover.toList(), location = destination, failed = true))
    }

    private suspend fun FileOps.publishLocked(
        item: Ticket, requested: String, allowSkip: Boolean = false,
        write: (String, List<Volume>) -> File
    ): File? {
        val caller = currentCoroutineContext()
        return serialized {
            caller.ensureActive()
            publish(item, requested, allowSkip, write)
        }
    }

    private fun publish(
        item: Ticket, requested: String, allowSkip: Boolean = false,
        write: (String, List<Volume>) -> File
    ): File? {
        val name = item.nextName ?: requested
        // The platform grant query may block. Validate the original bindings
        // against its resulting volume snapshot, never take a fresh selection.
        val mounted = Volumes.list(app)
        if (mounted.isEmpty()) throw SecurityException()
        return try {
            write(name, mounted).also { item.nextName = null }
        } catch (_: FileAlreadyExistsException) {
            throw Conflict(name, rename = true, skip = allowSkip)
        }
    }

    private suspend fun mutate(
        ticket: Ticket, command: Command.Files, roots: List<Volume>, ops: FileOps, affected: MutableSet<File>,
        changedTrees: MutableSet<File>, guard: MutationScope
    ) {
        val op = command.op
        val entries = command.entries
        val worker = currentCoroutineContext().job
        require(entries.isNotEmpty())
        if (entries.any { it.pending }) throw StaleEntry("文件仍在写入或尚未就绪，请完成后再试")
        // Reject a mixed group before processing its first valid member. FileOps also
        // rechecks the actual binding, journal and content at the deletion boundary.
        if (op == Op.PURGE) {
            if (!entries.mayPurge()) throw IOException("恢复记录不完整")
            if (entries.size > 1) {
                // The list may be older than the confirmation. Do not irreversibly remove
                // a single payload if any selected receipt or tree is already invalid.
                val checked = hashSetOf<String>()
                for (entry in entries) {
                    if (!checked.add(entry.path)) throw StaleEntry()
                    val current = ops.preflightPurge(entry.path)
                    if (!Browser.trash(current).sameActionTarget(entry))
                        throw StaleEntry("回收记录已变化，本批未删除")
                }
                guard.verify(Volumes.list(app))
            }
        }
        val dest = command.destination?.let { Boundaries.checked(it, roots) }
        if (dest != null) affected.add(dest)
        val multi = entries.size > 1
        if (op == Op.ZIP || op == Op.BATCH_RENAME) {
            prepareSources(ticket, entries, roots, guard)
            entries.forEach { row -> File(row.path).parentFile?.let { affected.add(it) } }
            // Reuse the attributes already read for path safety. Another process can
            // swap an earlier selection while we are verifying a later one.
            val snapshots = HashMap<File, BasicFileAttributes>(entries.size)
            ops.onGroupCheck { file, actual ->
                if (actual.fileKey() == null || snapshots[file]?.matches(actual) != true)
                    throw StaleEntry("选中的文件已被替换或修改，请重新选择")
            }
            if (op == Op.ZIP) {
                val name = command.name.ifBlank { "归档.zip" }
                ticket.published = ops.publishLocked(ticket, name) { next, mounted ->
                    val sources = verifiedSources(ticket, entries, mounted, guard, worker, snapshots)
                    ops.zip(sources, requireNotNull(sources.first().parentFile), next)
                }
                ticket.published?.parentFile?.let { publishCommit(ticket, op, parents = setOf(it)) }
            } else {
                try {
                    val (sources, targets) = ops.serialized {
                        val selected = verifiedSources(ticket, entries, Volumes.list(app), guard, worker, snapshots)
                        val names = linkedMapOf<File, String>()
                        for ((i, file) in selected.withIndex()) {
                            val ext = entries[i].ext
                            val suffix = if (ext.isBlank() || entries[i].dir) "" else "." + file.extension
                            names[file] = command.name + (i + 1).toString().padStart(2, '0') + suffix
                        }
                        selected to ops.batchRename(names)
                    }
                    // A successful rename transaction is beyond its rollback window.
                    ticket.completed = entries.size
                    for ((i, file) in sources.withIndex()) {
                        publishCommit(ticket, op, removed = entries[i], parents =
                            setOfNotNull(file.parentFile, targets[i].parentFile), movedTo = targets[i])
                    }
                    // All names have committed. Save an atomic path mapping
                    // before the first cancellable index write.
                    remap(ticket, targets.indices.associate { entries[it].path to targets[it].path })
                    // Record the entire physical commit before any cancellable index writes.
                    for (i in targets.indices) if (entries[i].dir) {
                        changedTrees.add(File(entries[i].path))
                        changedTrees.add(targets[i])
                    }
                    for (i in targets.indices) relocated(ticket, entries[i], targets[i], roots)
                } catch (e: FileAlreadyExistsException) {
                    throw Conflict(command.name, rename = false, skip = false)
                }
            }
            ticket.completed = entries.size
            return
        }
        for (i in ticket.completed until entries.size) {
            ticket.currentItem = i + 1
            val entry = entries[i]
            currentCoroutineContext().ensureActive()
            if (!Volumes.granted(app)) throw SecurityException()
            if (op == Op.RESTORE) {
                val parent = dest ?: File(entry.evidence).parentFile ?: throw StaleEntry()
                val result = ops.publishLocked(ticket, command.name.ifBlank { entry.name }, multi) { name, mounted ->
                    guard.verifyTarget(parent, mounted)
                    ops.restoreConfirmed(entry.path, name, parent, { current ->
                        // Untrusted metadata can change without redirecting the captured
                        // destination. Every restore still requires the selected payload.
                        if (entry.trashPayload == null || entry.trashPayload != current.payloadBinding ||
                            entry.identity != "lost" && !Browser.trash(current).sameActionTarget(entry))
                            throw StaleEntry("回收记录已变化，请重新选择")
                    }, { metadata -> guard.verifyRestoreTree(entry.path, metadata) }) { restored ->
                        ticket.completed = i + 1
                        ticket.published = restored
                        affected.add(parent)
                        if (entry.dir) changedTrees.add(restored)
                        publishCommit(ticket, op, removed = entry, parents = setOf(parent))
                    }
                }
                if (result != null) {
                    result.parentFile?.let { affected.add(it) }
                    if (entry.dir) changedTrees.add(result)
                    ticket.published = result
                }
            } else if (op == Op.PURGE) {
                if (entry.identity != entry.path) throw IOException("恢复记录不完整")
                // The unlink itself commits. Progress and receipt cleanup may be
                // interrupted afterwards, but the row must already be retired.
                // Compare the confirmed receipt with the very record about to
                // be verified and erased. No second slot enumeration or file read.
                ops.purgeConfirmed(entry.path, ::purgeFileChangeTime, { current ->
                    if (!Browser.trash(current).sameActionTarget(entry))
                        throw StaleEntry("回收记录已变化，请重新选择")
                }) {
                    ticket.completed = i + 1
                    publishCommit(ticket, op, removed = entry)
                }
            } else {
                val selection = listOf(entry)
                prepareSources(ticket, selection, roots, guard)
                val original = File(entry.path)
                val parent = requireNotNull(original.parentFile)
                affected.add(parent)
                val defaultName = if (op == Op.UNZIP) original.nameWithoutExtension else entry.name
                if (op == Op.TRASH) {
                    val receipt = ops.serialized {
                        ops.trash(verifiedSources(ticket, selection, Volumes.list(app), guard, worker).single())
                    }
                    val row = Browser.trash(receipt)
                    ticket.recover.add(row)
                    if (entry.dir) changedTrees.add(original)
                    ticket.completed = i + 1
                    publishCommit(ticket, op, removed = entry, added = row, parents = setOf(parent))
                    try {
                        if (!app.index.forgetCommitted(entry) {
                                verifiedAbsentAfterCommit(ticket, entry, original, parent, guard)
                            }) ticket.indexRepairPending = true
                    } catch (stop: CancellationException) {
                        throw stop
                    } catch (_: Exception) {
                        // Filesystem commit already succeeded; retain the receipt and
                        // affected parent for sync.edit's finally reconciliation.
                        ticket.indexRepairPending = true
                    }
                } else {
                    var movedReceipt: TrashEntry? = null
                    val result = ops.publishLocked(ticket, command.name.ifBlank { defaultName }, multi) { name, mounted ->
                        val source = verifiedSources(ticket, selection, mounted, guard, worker).single()
                        when (op) {
                            Op.COPY -> ops.copy(source, requireNotNull(dest), name)
                            Op.CUT -> ops.move(source, requireNotNull(dest), name) { movedReceipt = it }
                            Op.RENAME -> ops.rename(source, name)
                            Op.UNZIP -> ops.unzip(source, parent, name)
                            else -> throw IllegalArgumentException("非法操作")
                        }
                    }
                    if (result != null) {
                        // Persist the queue cursor before derived metadata. An index fault
                        // after a successful filesystem move must not cause that move to replay.
                        ticket.completed = i + 1
                        ticket.published = result
                        if (entry.dir || op == Op.UNZIP) changedTrees.add(result)
                        if (op == Op.CUT || op == Op.RENAME) {
                            if (entry.dir) changedTrees.add(original)
                            publishCommit(ticket, op, removed = entry, added = movedReceipt?.let { Browser.trash(it) },
                                parents = setOfNotNull(parent, result.parentFile), movedTo = result)
                            if (movedReceipt != null) ticket.crossVolume = true
                            remap(ticket, mapOf(entry.path to result.path))
                            relocated(ticket, entry, result, roots)
                        } else {
                            publishCommit(ticket, op, parents = setOfNotNull(result.parentFile))
                        }
                    }
                }
            }
            ticket.completed = i + 1
        }
    }

    /**
     * Exact indexed identity can be reused by an unrelated occupant (for example inode
     * reuse with the same length and timestamp). Never forget even that row unless its
     * authorized, currently bound parent still exists and its actual name is absent.
     * This callback runs within the index write transaction, after physical commit.
     */
    private fun verifiedAbsentAfterCommit(
        ticket: Ticket, entry: Entry, original: File, parent: File, guard: MutationScope
    ): Boolean = try {
        val live = { Volumes.granted(app) && ticket.access == generation.get() &&
            ticket.grantGeneration == app.storageGrants.generation.value }
        if (!live()) false else {
            val mounted = Volumes.list(app)
            guard.verify(mounted)
            val volume = mounted.singleOrNull { Boundaries.within(original.path, it.root) }
            if (volume == null || (entry.root.isNotEmpty() && entry.root != volume.root) ||
                Boundaries.skipChild(volume, original)) false else {
                val folder = Boundaries.checked(parent, mounted).toPath()
                val before = Files.readAttributes(folder, java.nio.file.attribute.BasicFileAttributes::class.java,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS)
                val absent = before.isDirectory && before.fileKey() != null &&
                    Files.notExists(original.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
                val after = Files.readAttributes(
                    Boundaries.checked(parent, Volumes.list(app)).toPath(),
                    java.nio.file.attribute.BasicFileAttributes::class.java, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                absent && after.isDirectory && before.fileKey() == after.fileKey() && live()
            }
        }
    } catch (_: Exception) {
        // Access denied, replaced parent, offline volume and ambiguous stat do not
        // prove deletion. The index owner can repair only after a valid local scan.
        false
    }

    private fun remap(ticket: Ticket, locations: Map<String, String>) {
        try {
            app.options.moved(locations)
        } catch (_: RuntimeException) {
            // The filesystem already committed. Never repeat the move.
            ticket.shortcutsPending = true
        }
    }

    private suspend fun relocated(
        ticket: Ticket, entry: Entry, to: File, roots: List<Volume>
    ) {
        val root = roots.first { Boundaries.within(to.path, it.root) }
        try {
            if (IgnoreRules(app.options.ignored).excludesTree(to, root.root)) {
                app.index.forget(entry.path)
                app.index.forget(to.path)
            } else if (!app.index.relocateCommitted(entry, to.path, root.root)) {
                ticket.indexRepairPending = true
            }
        } catch (stop: CancellationException) {
            throw stop
        } catch (_: Exception) {
            // The committed file is the authority. Report stale search metadata,
            // keep the repair parents, and continue the remaining selection.
            ticket.indexRepairPending = true
        }
    }

    private suspend fun prepareSources(
        ticket: Ticket, entries: List<Entry>, roots: List<Volume>, guard: MutationScope
    ) {
        val current = currentCoroutineContext().job
        fun cancelled() = !current.isActive || ticket.cancelled || ticket.access != generation.get() ||
            ticket.grantGeneration != app.storageGrants.generation.value
        for (entry in entries) {
            if (cancelled()) throw CancellationException()
            guard.verifySource(entry, roots)
            val file = Browser.verified(entry, roots)
            app.readiness.requireReadyForOperation(file, roots, entry.dir, ::cancelled)
                ?.let { guard.verifySourceTree(file.path, it) }
            if (cancelled()) throw CancellationException()
            if (!Volumes.granted(app)) throw SecurityException()
        }
    }

    // Only the selected group crosses the media and permission query boundary.
    // This is the same final check for both direct operations and named publications.
    private fun verifiedSources(
        ticket: Ticket, entries: List<Entry>, now: List<Volume>, guard: MutationScope, current: Job,
        snapshots: MutableMap<File, BasicFileAttributes>? = null
    ): List<File> {
        if (now.isEmpty()) throw SecurityException()
        guard.verify(now)
        return entries.map { entry ->
            if (!current.isActive || ticket.cancelled || ticket.access != generation.get() ||
                ticket.grantGeneration != app.storageGrants.generation.value) throw CancellationException()
            guard.verifySource(entry, now)
            Browser.verified(entry, now, snapshots = snapshots)
        }
    }

    private fun incomingMetadata(uri: Uri): Pair<String, Long?> {
        require(uri.scheme == "content" && uri.authority != null)
        val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cursor = try {
            app.contentResolver.query(uri, columns, null, null, null)
        } catch (_: IllegalArgumentException) {
            // Some providers only implement the display-name column.
            app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        }
        return cursor?.use {
            if (!it.moveToFirst()) return@use null
            val nameColumn = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val sizeColumn = it.getColumnIndex(OpenableColumns.SIZE)
            val display = if (nameColumn >= 0) it.getString(nameColumn) else null
            val name = display?.takeIf { value ->
                value.isNotBlank() && '/' !in value && '\\' !in value
            } ?: "导入文件"
            val size = if (sizeColumn >= 0 && !it.isNull(sizeColumn)) {
                it.getString(sizeColumn)?.toLongOrNull()?.takeIf { bytes -> bytes >= 0 }
            } else null
            name to size
        } ?: ("导入文件" to null)
    }

    internal fun errorText(error: Exception): String = when (error) {
        // ArchiveRuleException uses fixed, localised rules, not platform messages.
        is ArchiveRuleException -> error.message ?: "压缩包内容无法读取"
        is StaleEntry -> error.message ?: "项目状态已变化或暂不可用，请核对后重新选择"
        is FileAlreadyExistsException -> "目标中存在同名项目，未覆盖。请换一个名称。"
        is SecurityException -> "权限已变更，请重新授权"
        is java.nio.file.NoSuchFileException -> "文件或原文件夹不存在，请刷新"
        is java.nio.file.NotDirectoryException -> "目标目录不存在或已被替换"
        is java.nio.file.AccessDeniedException -> "没有读写此位置的权限"
        is ErrnoException -> when (error.errno) {
            OsConstants.ENOENT -> "文件或原文件夹不存在，请刷新"
            OsConstants.ENOTDIR -> "目标目录不存在或已被替换"
            OsConstants.EACCES, OsConstants.EPERM -> "没有读写此位置的权限"
            OsConstants.EROFS -> "存储设备为只读"
            OsConstants.ENOSPC, OsConstants.EDQUOT -> "存储空间不足"
            OsConstants.ENODEV, OsConstants.ENXIO -> "存储设备不可用，请检查连接"
            OsConstants.EBUSY, OsConstants.ETXTBSY -> "文件正在使用，请稍后重试"
            OsConstants.EEXIST -> "目标中存在同名项目，未覆盖。请换一个名称。"
            else -> "读写失败，请检查存储设备"
        }
        is FileSystemException -> {
            val reason = error.reason.orEmpty().lowercase(java.util.Locale.ROOT)
            when {
                "no space" in reason || "quota" in reason -> "存储空间不足"
                "busy" in reason -> "文件正在使用，请稍后重试"
                "read-only" in reason -> "存储设备为只读"
                "no such device" in reason -> "存储设备不可用，请检查连接"
                "permission denied" in reason -> "没有读写此位置的权限"
                else -> "读写失败，请检查目标位置"
            }
        }
        is IOException -> error.message?.takeIf { s ->
            s.length in 1..70 && s.none { it in "/\\\n" } && s.first().code in 0x3400..0x9fff
        } ?: "未能完成读写，请检查权限与可用空间"
        else -> "未完成操作，请刷新后核对结果"
    }
}

internal fun formatBytes(n: Long): String {
    val unit = listOf("B", "KB", "MB", "GB", "TB")
    var scaled = n.toDouble()
    var i = 0
    while (scaled >= 1024 && i < unit.lastIndex) {
        i++
        scaled /= 1024
    }
    return if (i == 0) "$n B" else String.format(java.util.Locale.ROOT, "%.1f %s", scaled, unit[i])
}
