package com.wangfind.android.storage

import android.content.Context
import android.media.MediaScannerConnection
import com.wangfind.android.ops.matches
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal typealias ScanFiles = (List<String>, (String) -> Unit) -> Unit

/**
 * Best-effort system notification for files written by this process. The operation queue
 * supplies an IO scope. Local indexing is independent of callbacks and queue capacity.
 */
internal class MediaPublisher(
    private val scope: CoroutineScope,
    private val available: () -> List<Volume>,
    private val policy: PublicationPolicy,
    private val scan: ScanFiles,
    private val interval: Long = 300,
    private val timeout: Long = 4_000,
    private val settled: (Set<File>) -> Unit = {}
) {
    constructor(context: Context, scope: CoroutineScope, settled: (Set<File>) -> Unit = {}) : this(
        scope, { Volumes.list(context) }, PublicationPolicy(context.packageName, context.contentResolver::query),
        { paths, done ->
            MediaScannerConnection.scanFile(context, paths.toTypedArray(), null) { path, _ ->
                if (path != null) done(path)
            }
        }, settled = settled
    )

    private class Candidate(
        val file: File, val expected: BasicFileAttributes, val volume: Volume, val mount: Any,
        val session: Long
    ) {
        fun valid(roots: List<Volume>): Boolean = try {
            roots.any { it.dir == volume.dir && it.mediaName == volume.mediaName } &&
                snapshot(volume.dir).fileKey() == mount &&
                expected.matches(snapshot(Boundaries.checked(file, roots, allowRoot = false))) &&
                visibleToMedia(file, volume.dir)
        } catch (_: Exception) {
            false
        }
    }

    private val queue = linkedMapOf<File, Candidate>()
    private val generation = AtomicLong()
    val access: Long get() = generation.get()

    fun invalidateAccess() {
        synchronized(queue) {
            generation.incrementAndGet()
            queue.clear()
        }
    }

    private val wake = Channel<Unit>(Channel.CONFLATED)

    init {
        scope.launch {
            try {
                for (signal in wake) {
                    delay(interval)
                    while (isActive) {
                        val batch = next()
                        if (batch.isEmpty()) break
                        try {
                            drain(batch)
                        } catch (cancelled: CancellationException) {
                            currentCoroutineContext().ensureActive()
                        } catch (_: Exception) {
                            // Provider failure or an unavailable volume. No retry loop.
                        }
                        if (synchronized(queue) { queue.isEmpty() }) break
                        delay(interval)
                    }
                }
            } finally {
                wake.close()
                synchronized(queue) { queue.clear() }
            }
        }
    }

    /** Called synchronously by FileOps on its writer thread, never by the general scanner. */
    fun published(file: File, attrs: BasicFileAttributes, roots: List<Volume>, session: Long = access) {
        if (!scope.isActive || !attrs.isRegularFile || attrs.fileKey() == null || !file.isAbsolute) return
        val volume = roots.singleOrNull { Boundaries.within(file.path, it.root) } ?: return
        val relative = file.path.removePrefix(volume.root)
        if (relative.isEmpty() || FileFacts.hidden(relative) || FileFacts.temporary(file.name) ||
            FileFacts.noisy(relative.substringBeforeLast('/'))) return
        val mount = try {
            snapshot(volume.dir).fileKey() ?: return
        } catch (_: Exception) {
            return
        }
        synchronized(queue) {
            if (session != access || !scope.isActive || queue.size >= CAPACITY && file !in queue) return
            queue[file] = Candidate(file, attrs, volume, mount, session)
        }
        wake.trySend(Unit)
    }

    private fun next(): List<Candidate> = synchronized(queue) {
        val result = ArrayList<Candidate>(PublicationPolicy.MAX_BATCH)
        val iterator = queue.values.iterator()
        while (result.size < PublicationPolicy.MAX_BATCH && iterator.hasNext()) {
            result.add(iterator.next())
            iterator.remove()
        }
        result
    }

    private suspend fun drain(batch: List<Candidate>) {
        val token = batch.first().session
        if (token != access) return
        val roots = available()
        if (roots.isEmpty()) return
        val eligible = mutableListOf<Candidate>()
        for ((volume, entries) in batch.filter { it.valid(roots) }.groupBy { it.volume }) {
            if (token != access) return
            val allowed = withTimeoutOrNull(timeout) { policy.allowed(volume, entries.map { it.file }) }
                ?: continue
            eligible.addAll(entries.filter { it.file in allowed })
        }
        if (token != access || eligible.isEmpty()) return
        // A grant, mount, file or parent can change during the provider query.
        val current = available()
        val approved = eligible.filter { it.valid(current) }
        if (approved.isEmpty()) return
        currentCoroutineContext().ensureActive()
        val paths = approved.map { it.file.path }
        val pending = Collections.synchronizedSet(paths.toMutableSet())
        val completed = CompletableDeferred<Unit>()
        try {
            if (token != access) return
            scan(paths) { path ->
                if (pending.remove(path) && pending.isEmpty()) completed.complete(Unit)
            }
            // A vendor may omit callbacks. Bound both memory and drain rate in that case.
            withTimeoutOrNull(timeout) { completed.await() }
        } finally {
            pending.clear()
        }
        if (token != access) return
        val after = available()
        val parents = approved.filter { it.valid(after) }.mapNotNullTo(linkedSetOf()) { it.file.parentFile }
        if (token == access && parents.isNotEmpty()) settled(parents)
    }

    companion object {
        const val CAPACITY = 512

        private fun snapshot(file: File): BasicFileAttributes =
            Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)

        private fun visibleToMedia(file: File, root: File): Boolean {
            var folder = file.parentFile
            while (folder != null && Boundaries.within(folder.path, root.path)) {
                if (!Files.notExists(folder.toPath().resolve(".nomedia"), NOFOLLOW_LINKS)) return false
                if (folder == root) return true
                folder = folder.parentFile
            }
            return false
        }
    }
}
