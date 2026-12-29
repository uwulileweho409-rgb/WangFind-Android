package com.wangfind.android.storage

import android.annotation.TargetApi
import android.content.ContentResolver
import android.os.Bundle
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.provider.DocumentsContract
import com.wangfind.android.WangFind
import com.wangfind.android.model.Entry
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Binder-side metadata search. Never enumerate the volume, start a scan, or change UI roots. */
internal class DocumentSearch(
    private val name: String,
    private val types: List<String> = emptyList(),
    private val minSize: Long = -1,
    private val modifiedSince: Long = -1,
    private val offset: Int = 0,
    private val limit: Int = DEFAULT_LIMIT,
    val honored: Array<String> = emptyArray()
) {
    data class Hit(val file: File, val facts: Facts)

    /** Neither Android search callback receives a caller signal. Interrupt native SQLite and
     * MediaStore queries on access changes and also check cancellation between pages. */
    fun find(app: WangFind, volume: Volume, start: Long): List<Hit> {
        if (limit == 0) return emptyList()
        val signal = CancellationSignal()
        val generation = app.storageGrants.generation
        val retire = app.processScope.launch(start = CoroutineStart.UNDISPATCHED) {
            generation.first { it != start }
            signal.cancel()
        }
        fun checkAccess() {
            if (generation.value != start || !Volumes.granted(app)) throw FileNotFoundException()
            if (Thread.currentThread().isInterrupted) throw OperationCanceledException()
            signal.throwIfCanceled()
        }
        try {
            val rules = IgnoreRules(app.options.ignored)
            val roots = listOf(volume)
            val results = mutableListOf<Hit>()
            var skip = offset
            var beforeId: Long? = null
            while (results.size < limit) {
                checkAccess()
                val page = app.index.searchDocuments(
                    volume.root, name, minSize, modifiedSince, beforeId, BATCH, signal
                )
                if (page.isEmpty()) break
                beforeId = page.last().id
                val candidates = page.mapNotNull { row ->
                    signal.throwIfCanceled()
                    candidate(roots, row, rules)
                }
                checkAccess()
                val blocked = app.readiness.blocked(candidates.map { it.file }, roots, signal)
                checkAccess()
                for (hit in candidates) {
                    if (hit.file.path in blocked || hit.facts != live(hit.file, roots)) continue
                    if (skip > 0) skip-- else results.add(hit)
                    if (results.size == limit) break
                }
                if (page.size < BATCH) break
            }
            checkAccess()
            return results
        } finally {
            retire.cancel()
        }
    }

    private fun candidate(roots: List<Volume>, row: Entry, rules: IgnoreRules): Hit? {
        val file = File(row.path)
        val root = roots.single().root
        if (row.root != root || file.name != row.name || !row.path.startsWith("$root/") ||
            FileFacts.hidden(row.path.substring(root.length + 1)) || FileFacts.temporary(row.name) ||
            rules.excludesTree(file, root)) return null
        // Match the MIME published by queryDocument, even when MediaStore supplied a different hint.
        if (types.isNotEmpty() && !AttachmentTypes.accepts(types, FileFacts.mime(row.name))) return null
        val facts = live(file, roots) ?: return null
        if (facts.directory || facts.identity.isBlank() || facts.identity != row.identity ||
            facts.bytes != row.size || facts.modified != row.modified) return null
        return Hit(file, facts)
    }

    private fun live(file: File, roots: List<Volume>): Facts? = try {
        Boundaries.stat(Boundaries.checked(file, roots, allowRoot = false))
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    } catch (_: android.system.ErrnoException) {
        null
    }

    companion object {
        private const val DEFAULT_LIMIT = 64
        private const val BATCH = 96
        private const val MAX_LIMIT = 256

        @TargetApi(29)
        val supported = listOf(
            DocumentsContract.QUERY_ARG_DISPLAY_NAME, DocumentsContract.QUERY_ARG_MIME_TYPES,
            DocumentsContract.QUERY_ARG_FILE_SIZE_OVER, DocumentsContract.QUERY_ARG_LAST_MODIFIED_AFTER
        )

        @TargetApi(29)
        fun from(args: Bundle): DocumentSearch? {
            val name = args.getString(DocumentsContract.QUERY_ARG_DISPLAY_NAME).orEmpty()
            val requested = args.getStringArray(DocumentsContract.QUERY_ARG_MIME_TYPES)
            if (requested == null && args.containsKey(DocumentsContract.QUERY_ARG_MIME_TYPES)) return null
            val normalized = if (requested.isNullOrEmpty()) emptyList()
                else AttachmentTypes.requested(null, requested) ?: return null
            val limit = args.getInt(ContentResolver.QUERY_ARG_LIMIT, DEFAULT_LIMIT)
            val offset = args.getInt(ContentResolver.QUERY_ARG_OFFSET, 0)
            val honored = supported.filter(args::containsKey).toMutableList()
            if (args.containsKey(ContentResolver.QUERY_ARG_LIMIT) && limit in 0..MAX_LIMIT) {
                honored += ContentResolver.QUERY_ARG_LIMIT
            }
            if (args.containsKey(ContentResolver.QUERY_ARG_OFFSET) && offset >= 0) {
                honored += ContentResolver.QUERY_ARG_OFFSET
            }
            // Android 12 DocumentsContract's matching helper includes the specified thresholds.
            return DocumentSearch(
                name, normalized, args.getLong(DocumentsContract.QUERY_ARG_FILE_SIZE_OVER, -1),
                args.getLong(DocumentsContract.QUERY_ARG_LAST_MODIFIED_AFTER, -1),
                offset.coerceAtLeast(0), limit.coerceIn(0, MAX_LIMIT), honored.toTypedArray()
            )
        }
    }
}
