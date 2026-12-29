package com.wangfind.android.storage

import android.net.Uri
import android.os.CancellationSignal
import android.provider.DocumentsContract
import com.wangfind.android.WangFind
import com.wangfind.android.model.Entry
import com.wangfind.android.model.MAX_ATTACHMENTS
import java.io.File
import java.io.FileNotFoundException
import kotlinx.coroutines.suspendCancellableCoroutine

/** Only issue opaque document IDs after the entire selection passes readiness and identity checks.
 * No permission is granted here. The Activity's result or Android chooser grants the final list. */
internal suspend fun attachmentUris(
    app: WangFind, entries: List<Entry>, roots: List<Volume>, checkAccess: () -> Unit
): List<Uri> = suspendCancellableCoroutine { continuation ->
    val signal = CancellationSignal()
    continuation.invokeOnCancellation { signal.cancel() }
    if (!continuation.isActive) return@suspendCancellableCoroutine
    continuation.resumeWith(runCatching {
        require(entries.size in 1..MAX_ATTACHMENTS && entries.distinctBy(Entry::path).size == entries.size)
        fun checked() {
            signal.throwIfCanceled()
            checkAccess()
        }
        fun unavailable(): Nothing = throw FileNotFoundException("文件已变化或无法读取，请重新选择")
        checked()
        val candidates = entries.map { entry ->
            signal.throwIfCanceled()
            val file = Boundaries.checked(File(entry.path), roots, allowRoot = false)
            val volume = roots.singleOrNull { Boundaries.within(file.path, it.root) } ?: unavailable()
            val facts = Boundaries.stat(file) ?: unavailable()
            Triple(file, volume, facts)
        }
        if (app.readiness.blocked(candidates.map { it.first }, roots, signal).isNotEmpty()) unavailable()
        checked()
        val mounted = Volumes.list(app)
        val records = candidates.mapIndexed { i, (file, volume, facts) ->
            signal.throwIfCanceled()
            val current = mounted.singleOrNull { it.root == volume.root && it.mediaName == volume.mediaName }
                ?: unavailable()
            ReadOnlyDocuments.verifiedFileRecord(file, current.root, entries[i], facts) {
                Boundaries.stat(Boundaries.checked(file, listOf(current), allowRoot = false))
            }
        }
        checked()
        val tokens = app.documents.issue(records)
        checked()
        tokens.map { DocumentsContract.buildDocumentUri(app.packageName + ".documents", it) }
    })
}
