package com.wangfind.android.storage

import android.content.ContentResolver
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.provider.MediaStore
import com.wangfind.android.index.FileIndex
import com.wangfind.android.model.Entry
import com.wangfind.android.ops.TreeInventory
import java.io.File
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import java.util.concurrent.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * A negative capability. Absence of an index record never grants the caller access.
 * Use only after the caller's normal volume, path and file-object checks. A positive
 * lifecycle signal is a veto even if another source is unavailable or out of date.
 */
internal class FileReadiness(
    private val index: FileIndex, private val readFacts: (File) -> Facts?, private val query: MediaQuery
) {
    constructor(index: FileIndex, query: MediaQuery) : this(index, Boundaries::stat, query)

    // The queue runs on IO. Cancellation must reach the provider while query() is
    // still blocked, before the job can finish or the next file can be inspected.
    suspend fun requireReadyForOperation(
        file: File, roots: List<Volume>, directory: Boolean, cancelled: () -> Boolean
    ) = suspendCancellableCoroutine<String?> { continuation ->
        val signal = CancellationSignal()
        continuation.invokeOnCancellation { signal.cancel() }
        if (continuation.isActive) continuation.resumeWith(runCatching {
            if (directory) requireTreeReady(file, roots, signal, cancelled)
            else {
                requireReady(file, roots, signal = signal)
                null
            }
        })
    }

    fun requireReady(
        file: File, roots: List<Volume>, directory: Boolean = false, signal: CancellationSignal? = null
    ) {
        signal?.throwIfCanceled()
        val held = if (directory) index.hasWaitingChild(file.path, signal)
            else file.path in blocked(listOf(file), roots, signal)
        signal?.throwIfCanceled()
        if (held) throw StaleEntry(NOT_READY)
    }

    /**
     * A folder selection must not bypass a veto on an unindexed child. Walk just this selection,
     * including hidden folders, without following links or reading any file bytes. Never retain
     * an unbounded list, and stop on ambiguous or unreadable subtrees instead of skipping them.
     */
    fun requireTreeReady(
        directory: File, roots: List<Volume>, signal: CancellationSignal? = null, cancelled: () -> Boolean = { false }
    ): String {
        fun checkActive() {
            signal?.throwIfCanceled()
            if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException()
        }
        checkActive()
        val start = Boundaries.checked(directory, roots, allowRoot = false).toPath()
        val volume = roots.singleOrNull { Boundaries.within(directory.path, it.root) } ?: throw SecurityException()
        requireReady(directory, roots, directory = true, signal = signal)
        // Reuse this walk. A provider can reply after the child it inspected
        // disappeared, or after a partial download was added below a subfolder.
        val checked = TreeInventory(start)
        val batch = ArrayList<File>(BATCH_SIZE)
        fun flush() {
            checkActive()
            if (batch.isNotEmpty() && blocked(batch, roots, signal).isNotEmpty()) throw StaleEntry(NOT_READY)
            batch.clear()
            checkActive()
        }
        Files.walkFileTree(start, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                checkActive()
                if (!attrs.isDirectory || Boundaries.skipChild(volume, dir.toFile())) throw SecurityException()
                Boundaries.checked(dir.toFile(), roots, allowRoot = false)
                checked.add(dir, attrs)
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                checkActive()
                val child = file.toFile()
                if (file == start || !attrs.isRegularFile || Boundaries.skipChild(volume, child)) {
                    throw SecurityException()
                }
                if (FileFacts.temporary(child.name)) throw StaleEntry(NOT_READY)
                checked.add(file, attrs)
                batch.add(child)
                if (batch.size == BATCH_SIZE) flush()
                return FileVisitResult.CONTINUE
            }
        })
        flush()
        return checked.finish()
    }

    /** Only for previously checked file paths. Safe on cold provider startup, independent of UI roots. */
    fun blocked(files: List<File>, roots: List<Volume>, signal: CancellationSignal? = null): Set<String> {
        if (files.isEmpty()) return emptySet()
        signal?.throwIfCanceled()
        val result = index.blockedPaths(files.map { it.path }, signal).toMutableSet()
        val groups = linkedMapOf<Volume, MutableList<File>>()
        for (file in files) {
            if (file.path in result) continue
            val volume = roots.singleOrNull { Boundaries.within(file.path, it.root) }
            if (volume == null || FileFacts.temporary(file.name)) result.add(file.path)
            else if (Build.VERSION.SDK_INT >= 29) groups.getOrPut(volume) { mutableListOf() }.add(file)
        }
        for ((volume, candidates) in groups) {
            for (batch in candidates.chunked(BATCH_SIZE)) {
                signal?.throwIfCanceled()
                appendMediaHolds(volume, batch, result, signal ?: CancellationSignal())
            }
        }
        return result
    }

    @Suppress("DEPRECATION")
    private fun appendMediaHolds(
        volume: Volume, files: List<File>, result: MutableSet<String>, signal: CancellationSignal
    ) {
        if (Build.VERSION.SDK_INT < 29) return
        // Ignoring a folder removes its path rows. Check the selected objects independently.
        val retained = index.retainedMedia(volume.root, signal) {
            files.mapNotNull { file ->
                signal.throwIfCanceled()
                val facts = try {
                    readFacts(file)
                } catch (_: android.system.ErrnoException) {
                    null
                } ?: return@mapNotNull null
                Entry(file.path, file.name, root = volume.root, dir = facts.directory, size = facts.bytes,
                    modified = facts.modified, identity = facts.identity)
            }
        }
        // A provider query can veto more entries. Only an explicit release of each retained
        // flag on one unambiguous, exact path is sufficient for this operation.
        val released = hashSetOf<String>()
        val seen = hashSetOf<String>()
        val byPath = files.groupBy { it.path.lowercase(Locale.ROOT) }
        val options = Bundle().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION,
                "_data COLLATE NOCASE IN (" + files.joinToString(",") { "?" } + ")")
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, files.map { it.path }.toTypedArray())
            if (Build.VERSION.SDK_INT >= 30) {
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
                putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
            }
        }
        try {
            val volumeUri = MediaStore.Files.getContentUri(volume.mediaName)
            val uri = if (Build.VERSION.SDK_INT == 29) MediaStore.setIncludePending(volumeUri) else volumeUri
            val columns = if (Build.VERSION.SDK_INT >= 30) arrayOf("_data", "is_pending", "is_trashed")
                else arrayOf("_data", "is_pending")
            query(uri, columns, options, signal)?.use { cursor ->
                val path = cursor.getColumnIndex("_data")
                if (path < 0) return
                val pending = cursor.getColumnIndex("is_pending")
                val trashed = cursor.getColumnIndex("is_trashed")
                var examined = 0
                while (cursor.moveToNext()) {
                    signal.throwIfCanceled()
                    // Some providers ignore SQL selections. Bound inspection even on those devices.
                    if (++examined > files.size * 4 + 16) {
                        released.clear()
                        break
                    }
                    val current = cursor.getString(path) ?: continue
                    val matches = byPath[current.lowercase(Locale.ROOT)] ?: continue
                    if ((pending >= 0 && cursor.getInt(pending) != 0) ||
                        (trashed >= 0 && cursor.getInt(trashed) != 0)) {
                        for (item in matches) result.add(item.path)
                    }
                    val prior = retained[current] ?: continue
                    if (seen.add(current) &&
                        (prior.writing != true || pending >= 0 && cursor.getString(pending) == "0") &&
                        (prior.trashed != true || trashed >= 0 && cursor.getString(trashed) == "0")
                    ) released.add(current) else released.remove(current)
                }
            }
        } catch (cancelled: OperationCanceledException) {
            throw cancelled
        } catch (_: RuntimeException) {
            // MediaStore is supplementary. Lack of service cannot undo the local index veto.
            signal.throwIfCanceled()
            released.clear()
        } finally {
            for (path in retained.keys) if (path !in released) result.add(path)
        }
    }

    private companion object {
        const val BATCH_SIZE = 96
        const val NOT_READY = "文件仍在写入或尚未就绪，请完成后再试"
    }
}
