package com.wangfind.android.jobs

import android.net.Uri
import android.provider.OpenableColumns
import android.os.SystemClock
import com.wangfind.android.WangFind
import com.wangfind.android.model.Entry
import com.wangfind.android.model.mayPurge
import com.wangfind.android.model.Op
import com.wangfind.android.model.Progress
import com.wangfind.android.ops.FileOps
import com.wangfind.android.ops.PublishedMoveCancellation
import com.wangfind.android.ops.PublishedMoveException
import com.wangfind.android.storage.Boundaries
import com.wangfind.android.storage.Browser
import com.wangfind.android.storage.IgnoreRules
import com.wangfind.android.storage.MediaPublisher
import com.wangfind.android.storage.StaleEntry
import com.wangfind.android.storage.Volume
import com.wangfind.android.storage.Volumes
import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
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
    data class Create(val parent: File, val name: String, val directory: Boolean) : Command {
        override val title = if (directory) "新建文件夹" else "新建文件"
    }
    data class Incoming(val parent: File, val uri: Uri, val destinationScope: MutationScope? = null) : Command {
        override val title = "导入文件"
    }
    data class Files(
        val op: Op, val entries: List<Entry>, val name: String = "", val destination: File? = null,
        val destinationScope: MutationScope? = null,
        val selection: Deferred<MutationScope>? = null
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

internal data class QueueRow(val id: Long, val title: String, val status: String, val running: Boolean)
// Value equality would let StateFlow conflate two different prompts with identical
// filenames. Each instance is an action token for exactly one waiting operation.
internal class Collision(val title: String, val name: String, val canRename: Boolean, val canSkip: Boolean)
internal class OpResult(
    val message: String, val recover: List<Entry> = emptyList(),
    val location: File? = null, val size: Long? = null, val failed: Boolean = false
)

private class Ticket(
    val id: Long, val command: Command, val scope: Deferred<MutationScope>, val access: Long
) {
    @Volatile var cancelled = false
    @Volatile var job: Job? = null
    var nextName: String? = null
    var completed = 0
    var skipped = 0
    var published: File? = null
    var size: Long? = null
    var crossVolume = false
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
    private val _retry = MutableStateFlow<Command?>(null)
    val retry = _retry.asStateFlow()
    @Volatile private var decision: CompletableDeferred<String?>? = null
    @Volatile private var running: Ticket? = null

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
    fun submit(command: Command): Boolean {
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
        val item = Ticket(serial.incrementAndGet(), frozen, guard, generation.get())
        tickets[item.id] = item
        _rows.update { listOf(QueueRow(item.id, command.title, "等待中", true)) + it }
        if (channel.trySend(item).isSuccess) return true
        finish(item, "队列已满")
        return false
    }

    @Synchronized
    fun retryLast() {
        _retry.getAndUpdateCompat()?.let { if (!submit(it)) _retry.value = it }
    }

    private fun MutableStateFlow<Command?>.getAndUpdateCompat(): Command? {
        val value = this.value
        return if (compareAndSet(value, null)) value else null
    }

    fun cancel(id: Long? = null) {
        val item = if (id != null) tickets[id] else running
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
        running = item
        val command = item.command
        val total = if (command is Command.Files) command.entries.size else 1
        val current = currentCoroutineContext().job
        var tick = 0L
        _progress.value = Progress(command.title, "准备中")
        update(item, "执行中")
        var validated: MutationScope? = null
        try {
            val guard = item.scope.await()
            val mediaSession = media.access
            if (item.cancelled || item.access != generation.get()) throw CancellationException()
            val roots = Volumes.list(app)
            guard.verify(roots)
            validated = guard
            if (roots.isEmpty()) throw SecurityException()
            val ops = FileOps(
                roots.map { it.dir }, File(app.filesDir, "recovery"),
                progress = { p ->
                    val now = SystemClock.elapsedRealtime()
                    if (now - tick >= 100) {
                        tick = now
                        val info = "${item.completed + 1} / $total · ${p.files} 项 · ${formatBytes(p.bytes)}"
                        _progress.value = Progress(command.title, info)
                        update(item, info)
                    }
                },
                cancelled = { !current.isActive || item.cancelled || item.access != generation.get() }
            ).onPublished { file, attrs ->
                if (!item.cancelled && item.access == generation.get()) {
                    media.published(file, attrs, roots, mediaSession)
                }
            }
            if (command is Command.Files && command.op == Op.SIZE) {
                val entry = command.entries.single()
                val file = readySources(item, listOf(entry), roots, guard).single()
                item.size = ops.size(file)
                item.completed = 1
            } else {
                retryOnConflict(
                    attempt = {
                        val affected = linkedSetOf<File>()
                        app.sync.edit(affected) {
                            // A mount, volume ID or directory can change while the prompt is open.
                            guard.verify(Volumes.list(app))
                            when (command) {
                                is Command.Create -> {
                                    Boundaries.checked(command.parent, roots)
                                    affected.add(command.parent)
                                    item.published = publish(item, command.name) { name ->
                                        ops.create(command.parent, name, command.directory)
                                    }
                                }
                                is Command.Incoming -> {
                                    Boundaries.checked(command.parent, roots)
                                    affected.add(command.parent)
                                    val (name, expectedSize) = incomingMetadata(command.uri)
                                    if (item.cancelled || item.access != generation.get()) throw CancellationException()
                                    guard.verifyTarget(command.parent, Volumes.list(app))
                                    item.published = publish(item, name) { next ->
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
                                is Command.Files -> mutate(item, command, roots, ops, affected, guard)
                            }
                        }
                    },
                    decide = { problem -> collision(item, problem.name, problem.rename, problem.skip) },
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
            }
            finish(item, msg)
            publishResult(item, OpResult(msg, item.recover.toList(), item.published, item.size))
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
            val message = errorText(failure)
            if (validated != null && failure !is StaleEntry && failure !is SecurityException &&
                command is Command.Files &&
                command.op in setOf(Op.COPY, Op.CUT, Op.RESTORE, Op.ZIP, Op.UNZIP, Op.SIZE)) {
                val remaining = command.entries.drop(item.completed)
                synchronized(this) {
                    if (remaining.isNotEmpty() && !item.cancelled && generation.get() == item.access) {
                        _retry.value = command.copy(entries = remaining, destinationScope = validated)
                    }
                }
            }
            finish(item, message)
            publishResult(item, OpResult(message, item.recover.toList(), failed = true))
        } finally {
            _progress.value = null
            running = null
        }
    }

    @Synchronized
    private fun publishResult(item: Ticket, result: OpResult) {
        if (generation.get() == item.access) _results.tryEmit(result)
    }

    /** Publication already succeeded, so a rename prompt or retry could duplicate the user's data. */
    private fun reportIncompleteMove(item: Ticket, error: Exception, destination: File) {
        val note = error.message ?: "目标曾写入，请核对原位置、目标和回收站。"
        finish(item, note)
        publishResult(item, OpResult(note, item.recover.toList(), location = destination, failed = true))
    }

    private suspend fun publish(
        item: Ticket, requested: String, allowSkip: Boolean = false,
        write: (String) -> File
    ): File? {
        val name = item.nextName ?: requested
        currentCoroutineContext().ensureActive()
        if (!Volumes.granted(app)) throw SecurityException()
        return try {
            write(name).also { item.nextName = null }
        } catch (_: FileAlreadyExistsException) {
            throw Conflict(name, rename = true, skip = allowSkip)
        }
    }

    private suspend fun mutate(
        ticket: Ticket, command: Command.Files, roots: List<Volume>, ops: FileOps, affected: MutableSet<File>,
        guard: MutationScope
    ) {
        val op = command.op
        val entries = command.entries
        require(entries.isNotEmpty())
        if (entries.any { it.pending }) throw StaleEntry()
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
                    if (current.original.path != entry.evidence || current.trashedAt != entry.seen ||
                        current.directory != entry.dir || current.size != entry.size ||
                        current.original.name != entry.name) throw StaleEntry()
                }
                guard.verify(Volumes.list(app))
            }
        }
        val dest = command.destination?.let { Boundaries.checked(it, roots) }
        if (dest != null) affected.add(dest)
        val multi = entries.size > 1
        if (op == Op.ZIP || op == Op.BATCH_RENAME) {
            val sources = readySources(ticket, entries, roots, guard)
            sources.forEach { file -> file.parentFile?.let { affected.add(it) } }
            if (op == Op.ZIP) {
                val name = command.name.ifBlank { "归档.zip" }
                ticket.published = publish(ticket, name) {
                    ops.zip(sources, requireNotNull(sources.first().parentFile), it)
                }
            } else {
                val names = linkedMapOf<File, String>()
                for ((i, file) in sources.withIndex()) {
                    val ext = entries[i].ext
                    val suffix = if (ext.isBlank() || entries[i].dir) "" else "." + file.extension
                    names[file] = command.name + (i + 1).toString().padStart(2, '0') + suffix
                }
                try {
                    val targets = ops.batchRename(names)
                    for ((file, target) in sources.zip(targets)) relocated(file, target, roots, affected)
                } catch (e: FileAlreadyExistsException) {
                    throw Conflict(command.name, rename = false, skip = false)
                }
            }
            ticket.completed = entries.size
            return
        }
        for (i in ticket.completed until entries.size) {
            val entry = entries[i]
            currentCoroutineContext().ensureActive()
            if (!Volumes.granted(app)) throw SecurityException()
            if (dest != null) guard.verifyTarget(dest, roots)
            if (op == Op.RESTORE) {
                val parent = dest ?: File(entry.evidence).parentFile ?: throw StaleEntry()
                guard.verifyTarget(parent, roots)
                val result = publish(ticket, command.name.ifBlank { entry.name }, multi) {
                    ops.restore(entry.path, it, parent)
                }
                if (result != null) {
                    result.parentFile?.let { affected.add(it) }
                    if (result.isDirectory) affected.add(result)
                    ticket.published = result
                }
            } else if (op == Op.PURGE) {
                if (entry.identity != entry.path) throw IOException("恢复记录不完整")
                ops.purge(entry.path)
            } else {
                val original = readySources(ticket, listOf(entry), roots, guard).single()
                val parent = requireNotNull(original.parentFile)
                affected.add(parent)
                val defaultName = if (op == Op.UNZIP) original.nameWithoutExtension else entry.name
                if (op == Op.TRASH) {
                    val receipt = ops.trash(original)
                    ticket.recover.add(Browser.trash(receipt))
                    if (entry.dir) affected.add(original)
                    ticket.completed = i + 1
                    app.index.forget(original.path)
                } else {
                    val result = publish(ticket, command.name.ifBlank { defaultName }, multi) { name ->
                        // A conflicting target may have kept the dialog open for minutes.
                        guard.verifySource(entry, roots)
                        Browser.verified(entry, roots)
                        when (op) {
                            Op.COPY -> ops.copy(original, requireNotNull(dest), name)
                            Op.CUT -> ops.move(original, requireNotNull(dest), name)
                            Op.RENAME -> ops.rename(original, name)
                            Op.UNZIP -> ops.unzip(original, parent, name)
                            else -> throw IllegalArgumentException("非法操作")
                        }
                    }
                    if (result != null) {
                        // Persist the queue cursor before derived metadata. An index fault
                        // after a successful filesystem move must not cause that move to replay.
                        ticket.completed = i + 1
                        ticket.published = result
                        if (op == Op.CUT || op == Op.RENAME) {
                            if (roots.none { Boundaries.within(result.path, it.root) && Boundaries.within(original.path, it.root) }) {
                                ticket.crossVolume = true
                            }
                            relocated(original, result, roots, affected)
                        }
                        if (result.isDirectory) affected.add(result)
                    }
                }
            }
            ticket.completed = i + 1
        }
    }

    private suspend fun relocated(from: File, to: File, roots: List<Volume>, affected: MutableSet<File>) {
        val root = roots.first { Boundaries.within(to.path, it.root) }
        app.options.moved(from.path, to.path)
        affected.add(from)
        to.parentFile?.let { affected.add(it) }
        if (to.isDirectory) affected.add(to)
        if (IgnoreRules(app.options.ignored).excludesTree(to, root.root)) {
            // The file operation already succeeded. Only retire search records.
            app.index.forget(from.path)
            app.index.forget(to.path)
        } else {
            app.index.relocate(from.path, to.path, root.root)
        }
    }

    private suspend fun readySources(
        ticket: Ticket, entries: List<Entry>, roots: List<Volume>, guard: MutationScope
    ): List<File> {
        val current = currentCoroutineContext().job
        for (entry in entries) {
            current.ensureActive()
            guard.verifySource(entry, roots)
            val file = Browser.verified(entry, roots)
            if (entry.dir) {
                app.readiness.requireTreeReady(file, roots) {
                    !current.isActive || ticket.cancelled || ticket.access != generation.get()
                }
            } else {
                app.readiness.requireReady(file, roots)
            }
            if (!Volumes.granted(app)) throw SecurityException()
        }

        // Even a single MediaStore query can outlive a grant, source or destination.
        // Recheck the in-flight group against the original bindings after its last query.
        current.ensureActive()
        val now = Volumes.list(app)
        guard.verify(now)
        return entries.map { entry ->
            current.ensureActive()
            guard.verifySource(entry, now)
            Browser.verified(entry, now)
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

    private fun errorText(error: Exception): String = when (error) {
        is StaleEntry -> "选中的文件已变化或被替换，请刷新后重选"
        is FileAlreadyExistsException -> "目标中存在同名项目，未覆盖。请换一个名称。"
        is SecurityException -> "权限已变更，请重新授权"
        is java.nio.file.NoSuchFileException, is android.system.ErrnoException -> "文件或原文件夹不存在，请刷新"
        is java.nio.file.AccessDeniedException -> "没有读写此位置的权限"
        is FileSystemException -> if (error.reason?.contains("space", true) == true) "存储空间不足" else "写入失败，请检查目标位置"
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
