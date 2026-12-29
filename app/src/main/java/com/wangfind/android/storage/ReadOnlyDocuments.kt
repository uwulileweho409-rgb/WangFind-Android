package com.wangfind.android.storage

import android.annotation.TargetApi
import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.system.Os
import android.system.OsConstants
import com.wangfind.android.WangFind
import com.wangfind.android.R
import com.wangfind.android.model.Entry
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files

/**
 * The system picker sees only the volumes the user has already authorized.
 * A URI grant never conveys write permission. Input IDs are always untrusted.
 */
class ReadOnlyDocuments : DocumentsProvider() {
    private val app: Context get() = requireNotNull(context).applicationContext
    private val registry get() = book(app)
    private val generation get() = (app as WangFind).storageGrants.generation.value
    private fun authorized(start: Long) = Volumes.granted(app) && generation == start
    override fun onCreate() = true

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val start = generation
        val rows = MatrixCursor(projection ?: ROOT_COLUMNS)
        for (volume in Volumes.list(app)) {
            try {
                val doc = directoryId(app, volume.dir, listOf(volume))
                rows.append(mapOf(
                    Root.COLUMN_ROOT_ID to doc, Root.COLUMN_DOCUMENT_ID to doc,
                    Root.COLUMN_TITLE to app.getString(R.string.app_name),
                    Root.COLUMN_SUMMARY to volume.label, Root.COLUMN_ICON to R.mipmap.ic_launcher,
                    Root.COLUMN_AVAILABLE_BYTES to volume.dir.usableSpace,
                    Root.COLUMN_MIME_TYPES to "*/*",
                    Root.COLUMN_FLAGS to (Root.FLAG_LOCAL_ONLY or Root.FLAG_SUPPORTS_IS_CHILD or Root.FLAG_SUPPORTS_SEARCH)
                ).let { columns ->
                    if (Build.VERSION.SDK_INT >= 29) {
                        columns + (Root.COLUMN_QUERY_ARGS to DocumentSearch.supported.joinToString("\n"))
                    } else columns
                })
            } catch (_: Exception) {
                // A volume may have disappeared since the storage manager snapshot.
            }
        }
        if (!authorized(start)) {
            rows.close()
            return MatrixCursor(projection ?: ROOT_COLUMNS)
        }
        return rows
    }

    override fun querySearchDocuments(
        rootId: String, query: String?, projection: Array<out String>?
    ): Cursor = search(rootId, projection, query?.let { DocumentSearch(it) })

    @TargetApi(29)
    override fun querySearchDocuments(
        rootId: String, projection: Array<out String>?, queryArgs: Bundle
    ): Cursor = search(rootId, projection, DocumentSearch.from(queryArgs))

    private fun search(
        rootId: String, projection: Array<out String>?, request: DocumentSearch?
    ): Cursor {
        val start = generation
        val cursor = MatrixCursor(projection ?: DOCUMENT_COLUMNS)
        try {
            // A valid subdirectory ID must never stand in for a volume root.
            val roots = Volumes.list(app)
            val folder = resolve(rootId, roots).file
            val volume = roots.singleOrNull { it.dir == folder } ?: missing()
            if (!authorized(start)) missing()
            if (request == null) return cursor
            val hits = request.find(app as WangFind, volume, start)
            if (!authorized(start)) missing()
            if (hits.isNotEmpty()) {
                val ids = registry.issue(hits.map { DocumentRegistry.record(it.file.path, it.facts) })
                hits.forEachIndexed { index, hit -> cursor.addDocument(hit.file, hit.facts, volume, ids[index]) }
            }
            cursor.extras = Bundle().apply {
                putStringArray(ContentResolver.EXTRA_HONORED_ARGS, request.honored)
            }
            val current = Volumes.list(app).singleOrNull {
                it.root == volume.root && it.mediaName == volume.mediaName
            } ?: missing()
            if (resolve(rootId, listOf(current)).file != folder || !authorized(start)) missing()
            return cursor
        } catch (cancelled: android.os.OperationCanceledException) {
            cursor.close()
            if (!authorized(start)) missing()
            throw cancelled
        } catch (_: Exception) {
            cursor.close()
            missing()
        }
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val start = generation
        val volumes = Volumes.list(app)
        val (file, facts) = resolve(documentId, volumes)
        val root = volumes.firstOrNull { Boundaries.within(file.path, it.root) } ?: missing()
        val cursor = MatrixCursor(projection ?: DOCUMENT_COLUMNS)
        cursor.addDocument(file, facts, root, documentId)
        // MIME lookup can initialize platform services. Recheck at the actual handoff.
        if (!authorized(start)) {
            cursor.close()
            missing()
        }
        return cursor
    }

    override fun queryChildDocuments(
        parentDocumentId: String, projection: Array<out String>?, sortOrder: String?
    ): Cursor = children(parentDocumentId, projection, null)

    override fun queryChildDocuments(
        parentDocumentId: String, projection: Array<out String>?, queryArgs: Bundle?
    ): Cursor = children(parentDocumentId, projection, queryArgs)

    private fun children(
        parent: String, projection: Array<out String>?, queryArgs: Bundle?
    ): Cursor {
        val start = generation
        val roots = Volumes.list(app)
        val folder = resolve(parent, roots).file
        val root = roots.firstOrNull { Boundaries.within(folder.path, it.root) } ?: missing()
        val cursor = MatrixCursor(projection ?: DOCUMENT_COLUMNS)
        val limit = queryArgs?.getInt(android.content.ContentResolver.QUERY_ARG_LIMIT, 20_000)
            ?.coerceIn(1, 20_000) ?: 20_000
        var offset = queryArgs?.getInt(android.content.ContentResolver.QUERY_ARG_OFFSET, 0)?.coerceAtLeast(0) ?: 0
        val batch = ArrayList<Pair<File, Facts>>(128)
        fun flushPage() {
            if (batch.isEmpty()) return
            if (!authorized(start)) missing()
            val held = (app as WangFind).readiness.blocked(
                batch.filterNot { it.second.directory }.map { it.first }, roots
            )
            if (!authorized(start)) missing()
            val visible = batch.filterNot { it.first.path in held }
            val ready = visible.drop(offset).take(limit - cursor.count)
            offset = (offset - visible.size).coerceAtLeast(0)
            batch.clear()
            if (ready.isEmpty()) return
            val tokens = registry.issue(ready.map { (file, facts) -> DocumentRegistry.record(file.path, facts) })
            ready.forEachIndexed { i, (file, facts) -> cursor.addDocument(file, facts, root, tokens[i]) }
        }
        try {
            Files.newDirectoryStream(folder.toPath()).use { stream ->
                for (entry in stream) {
                    val file = entry.toFile()
                    if (Boundaries.skipChild(root, file) || file.name.startsWith('.')) continue
                    try {
                        val stat = Boundaries.stat(file) ?: continue
                        if (stat.identity.isBlank() || !stat.directory && FileFacts.temporary(file.name)) continue
                        batch.add(file to stat)
                        if (batch.size >= 128 || offset == 0 && cursor.count + batch.size >= limit) flushPage()
                        if (cursor.count >= limit) break
                    } catch (_: android.system.ErrnoException) {
                        // A single file vanished.
                    }
                }
            }
            flushPage()
            if (resolve(parent).file != folder || !authorized(start)) missing()
        } catch (_: Exception) {
            cursor.close()
            missing()
        }
        return cursor
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        return try {
            val start = generation
            val roots = Volumes.list(app)
            val parent = resolve(parentDocumentId, roots).file
            val child = resolve(documentId, roots).file
            parent.isDirectory && child.path.startsWith(parent.path + "/") && authorized(start)
        } catch (_: Exception) {
            false
        }
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("只提供读取访问")
        signal?.throwIfCanceled()
        val start = generation
        val file = resolve(documentId).file
        try {
            val before = Os.lstat(file.path)
            if (!OsConstants.S_ISREG(before.st_mode)) missing()
            val fd = Os.open(file.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK or
                (if (android.os.Build.VERSION.SDK_INT >= 27) OsConstants.O_CLOEXEC else 0), 0)
            try {
                signal?.throwIfCanceled()
                val stat = Os.fstat(fd)
                if (stat.st_dev != before.st_dev || stat.st_ino != before.st_ino ||
                    !OsConstants.S_ISREG(stat.st_mode) || !authorized(start)) missing()
                val checked = resolve(documentId).file
                val after = Os.lstat(checked.path)
                if (!OsConstants.S_ISREG(after.st_mode) || after.st_dev != stat.st_dev ||
                    after.st_ino != stat.st_ino || after.st_size != stat.st_size ||
                    before.st_size != stat.st_size || after.st_mtime != stat.st_mtime) missing()
                signal?.throwIfCanceled()
                if (!authorized(start)) missing()
                return ParcelFileDescriptor.dup(fd)
            } finally {
                Os.close(fd)
            }
        } catch (ex: android.os.OperationCanceledException) {
            throw ex
        } catch (_: Exception) {
            missing()
        }
    }

    private data class Resolved(val file: File, val facts: Facts)

    private fun resolve(id: String, volumes: List<Volume> = Volumes.list(app)): Resolved {
        try {
            val record = registry.lookup(id) ?: missing()
            val file = Boundaries.checked(File(record.path), volumes)
            val facts = Boundaries.stat(file) ?: missing()
            if (DocumentRegistry.record(file.path, facts) != record) missing()
            if (!facts.directory) {
                (app as WangFind).readiness.requireReady(file, volumes)
                // Readiness may block in MediaStore. Never return a different object's
                // metadata through a prior document ID, even when the path is reused.
                if (facts != Boundaries.stat(Boundaries.checked(file, volumes))) missing()
            }
            return Resolved(file, facts)
        } catch (_: Exception) {
            missing()
        }
    }

    private fun MatrixCursor.addDocument(
        file: File, facts: Facts, root: Volume, id: String
    ) {
        val display = file.name.ifEmpty { app.getString(R.string.app_name) }
        append(mapOf(
            Document.COLUMN_DOCUMENT_ID to id,
            Document.COLUMN_DISPLAY_NAME to display,
            Document.COLUMN_SIZE to if (facts.directory) null else facts.bytes,
            Document.COLUMN_MIME_TYPE to if (facts.directory) Document.MIME_TYPE_DIR else FileFacts.mime(display),
            Document.COLUMN_LAST_MODIFIED to facts.modified,
            Document.COLUMN_FLAGS to if (android.os.Build.VERSION.SDK_INT >= 30 &&
                facts.directory && blockTreeGrant(file, root)) {
                Document.FLAG_DIR_BLOCKS_OPEN_DOCUMENT_TREE
            } else 0
        ))
    }

    private fun MatrixCursor.append(row: Map<String, Any?>) {
        addRow(columnNames.map { row[it] }.toTypedArray())
    }

    companion object {
        private fun book(context: Context) = (context.applicationContext as WangFind).documents
        private val ROOT_COLUMNS = arrayOf(
            Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_SUMMARY,
            Root.COLUMN_AVAILABLE_BYTES, Root.COLUMN_MIME_TYPES, Root.COLUMN_FLAGS, Root.COLUMN_ICON
        ).let { if (Build.VERSION.SDK_INT >= 29) it + Root.COLUMN_QUERY_ARGS else it }
        private val DOCUMENT_COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS
        )

        internal fun blockTreeGrant(file: File, volume: Volume): Boolean {
            if (file.path == volume.root) return true
            if (file.parent != volume.root) return false
            return file.name.equals("Download", true) || file.name.equals("Downloads", true) ||
                file.name.equals("Android", true)
        }

        private fun missing(): Nothing = throw FileNotFoundException("文件已移走或授权不可用")

        internal fun directoryId(context: Context, folder: File, roots: List<Volume>): String {
            val file = Boundaries.checked(folder, roots)
            val facts = Boundaries.stat(file) ?: missing()
            if (!facts.directory || !Volumes.granted(context)) missing()
            return book(context).issue(listOf(DocumentRegistry.record(file.path, facts))).single()
        }

        /** Bind the selected version to the record itself. A readiness query can block. */
        internal fun verifiedFileRecord(
            file: File, root: String, selected: Entry?, observed: Facts, recheck: () -> Facts?
        ): DocumentRegistry.Record {
            if (observed.directory || observed.identity.isBlank() || FileFacts.temporary(file.name)) missing()
            if (selected != null && (selected.dir || selected.pending || selected.incompatible ||
                selected.path != file.path || selected.name != file.name ||
                selected.root.isNotEmpty() && selected.root != root ||
                selected.identity != observed.identity || selected.size != observed.bytes ||
                selected.modified != observed.modified)) missing()
            if (recheck() != observed) missing()
            return DocumentRegistry.record(file.path, observed)
        }

        fun uri(context: Context, entry: Entry, roots: List<Volume> = Volumes.list(context)): Uri =
            issueFile(context, File(entry.path), roots, entry)

        fun uri(context: Context, file: File, roots: List<Volume> = Volumes.list(context)): Uri =
            issueFile(context, file, roots, null)

        private fun issueFile(context: Context, file: File, roots: List<Volume>, selected: Entry?): Uri {
            val app = context.applicationContext as WangFind
            val access = app.storageGrants.generation
            val generation = access.value
            if (!Volumes.granted(app)) missing()
            val original = roots.singleOrNull { Boundaries.within(file.path, it.root) } ?: missing()
            val record = try {
                val checked = Boundaries.checked(file, roots, allowRoot = false)
                val observed = Boundaries.stat(checked) ?: missing()
                verifiedFileRecord(checked, original.root, selected, observed) {
                    app.readiness.requireReady(checked, roots)
                    val current = Volumes.list(app).singleOrNull {
                        it.root == original.root && it.mediaName == original.mediaName
                    } ?: missing()
                    if (access.value != generation) missing()
                    Boundaries.stat(Boundaries.checked(checked, listOf(current), allowRoot = false))
                }
            } catch (_: Exception) {
                missing()
            }
            val token = app.documents.issue(listOf(record)).single()
            if (!Volumes.granted(app) || access.value != generation) missing()
            return DocumentsContract.buildDocumentUri(app.packageName + ".documents", token)
        }
    }
}
