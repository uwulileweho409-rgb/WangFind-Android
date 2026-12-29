package com.wangfind.android.storage

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.provider.MediaStore
import com.wangfind.android.index.LifecycleEvidence
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import java.util.Locale

internal typealias MediaQuery = (Uri, Array<String>, Bundle, CancellationSignal) -> Cursor?

internal data class MediaDirectory(
    val hints: Map<String, MediaHint> = emptyMap(),
    val lifecycle: Map<String, LifecycleEvidence> = emptyMap()
)

/** Generation is a provider hint, not evidence that a file exists or was deleted. */
internal data class MediaGeneration(val version: String, val value: Long)
internal data class MediaCursor(val version: String, val completed: Long, val through: Long, val afterId: Long) {
    fun valid(): Boolean = version.isNotBlank() && version.length <= 1024 &&
        completed >= 0L && through >= completed && afterId >= 0L &&
        (through != completed || afterId == 0L)
}
internal data class MediaDelta(
    val parents: Set<File>, val checkpoint: MediaCursor, val more: Boolean, val uncertainEmpty: Boolean = false
)

/** Best-effort supplement. Filesystem enumeration remains authoritative even with zero media rows. */
class MediaCatalog internal constructor(
    private val generationProbe: (Volume) -> MediaGeneration?,
    private val query: MediaQuery
) {
    internal constructor(query: MediaQuery) : this({ null }, query)
    constructor(context: Context) : this({ volume ->
        if (Build.VERSION.SDK_INT < 30) null else try {
            val version = MediaStore.getVersion(context, volume.mediaName).orEmpty()
            val generation = MediaStore.getGeneration(context, volume.mediaName)
            MediaGeneration(version, generation).takeIf {
                it.version.isNotBlank() && it.version.length <= 1024 && it.value >= 0L
            }
        } catch (_: RuntimeException) {
            null
        }
    }, context.contentResolver::query)

    internal fun generation(volume: Volume): MediaGeneration? =
        generationProbe(volume)?.takeIf { it.version.isNotBlank() && it.version.length <= 1024 && it.value >= 0L }

    /**
     * Read one bounded, sorted generation window. The scanner publishes the
     * returned cursor only after filesystem observations and SQLite commit.
     * A row modified beyond the frozen upper bound belongs to the next window.
     * Deletions have no row to return; checkpoint/observer compensation remains required.
     */
    internal suspend fun generationChanges(
        volume: Volume, previous: MediaCursor?, current: MediaGeneration
    ): MediaDelta? {
        val usable = previous?.takeIf {
            it.valid() && it.version == current.version && it.through <= current.value
        }
        val completed = usable?.completed ?: 0L
        val through = usable?.through?.takeIf { it > completed } ?: current.value
        val after = if (usable != null && usable.through > completed) usable.afterId else 0L
        if (through == completed) {
            return MediaDelta(emptySet(), MediaCursor(current.version, completed, completed, 0L), false)
        }
        val context = currentCoroutineContext()
        return try {
            cancellableRead { signal ->
                val uri = MediaStore.Files.getContentUri(volume.mediaName)
                val options = arguments(
                    "_id > ? AND ((generation_added > ? AND generation_added <= ?) OR " +
                        "(generation_modified > ? AND generation_modified <= ?))",
                    listOf(after, completed, through, completed, through).map { it.toString() }.toTypedArray()
                )
                options.putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, "_id ASC")
                options.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
                options.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
                val parents = linkedSetOf<File>()
                var last = after
                var rows = 0
                var more = false
                val cursor = query(uri, arrayOf("_id", "relative_path", "generation_added", "generation_modified"),
                    options, signal) ?: return@cancellableRead null
                cursor.use { c ->
                    while (c.moveToNext()) {
                        context.ensureActive()
                        if (c.isNull(0) || c.isNull(2) || c.isNull(3)) return@cancellableRead null
                        val id = c.getLong(0)
                        val added = c.getLong(2)
                        val modified = c.getLong(3)
                        // Protect against OEMs ignoring selection or sorting. Missing
                        // or misordered evidence cannot move the durable cursor.
                        if (id <= last || (added !in (completed + 1)..through &&
                                modified !in (completed + 1)..through)) return@cancellableRead null
                        val parent = mediaParent(volume, c.getString(1) ?: "", relative = true)
                        if (rows >= 2048 || parent != null && parent !in parents && parents.size >= 96) {
                            more = true
                            break
                        }
                        if (parent != null) parents.add(parent)
                        rows++
                        last = id
                    }
                }
                val next = if (more) MediaCursor(current.version, completed, through, last)
                    else MediaCursor(current.version, through, through, 0L)
                // A generation which advanced while reading is consumed by a later page.
                MediaDelta(parents, next, more || through < current.value, uncertainEmpty = rows == 0)
            }
        } catch (ex: CancellationException) {
            throw ex
        } catch (_: RuntimeException) {
            context.ensureActive()
            null
        }
    }

    private fun mediaParent(volume: Volume, path: String, relative: Boolean): File? {
        if (relative && path.startsWith('/')) return null
        val dir = if (relative) File(volume.dir, path) else File(path).parentFile ?: return null
        if (!Boundaries.within(dir.path, volume.root)) return null
        val parts = dir.path.removePrefix(volume.root).trim('/').split('/')
        if (parts.any { it == "." || it == ".." || '\u0000' in it || Boundaries.internal(it) }) return null
        if (parts.first().equals("Android", ignoreCase = true) &&
            parts.getOrNull(1)?.lowercase(Locale.ROOT) in setOf("data", "obb", "sandbox")) return null
        return dir
    }

    // Run on the scanner's IO dispatcher. A completion listener on its Job would be
    // too late: a blocked query must observe cancellation before the coroutine exits.
    private suspend fun <T> cancellableRead(read: (CancellationSignal) -> T): T =
        suspendCancellableCoroutine { continuation ->
            val signal = CancellationSignal()
            continuation.invokeOnCancellation { signal.cancel() }
            if (continuation.isActive) continuation.resumeWith(runCatching { read(signal) })
        }

    private fun arguments(where: String, args: Array<String>) = Bundle().apply {
        putString(ContentResolver.QUERY_ARG_SQL_SELECTION, where)
        putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args)
    }

    suspend fun directory(volume: Volume, directory: File): Map<String, MediaHint> =
        snapshot(volume, directory).hints

    @Suppress("DEPRECATION")
    internal suspend fun snapshot(volume: Volume, directory: File): MediaDirectory {
        val api = Build.VERSION.SDK_INT
        val uri = MediaStore.Files.getContentUri(volume.mediaName)
        val where: String
        val args: Array<String>
        if (api >= 29) {
            val relative = directory.path.removePrefix(volume.root).trim('/').let {
                if (it.isEmpty()) "" else "$it/"
            }
            where = if (relative.isEmpty()) "(relative_path IS NULL OR relative_path = '')" else "relative_path = ?"
            args = if (relative.isEmpty()) emptyArray() else arrayOf(relative)
        } else {
            val escaped = directory.path.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
            where = "_data LIKE ? ESCAPE '\\' AND _data NOT LIKE ? ESCAPE '\\'"
            args = arrayOf("$escaped/%", "$escaped/%/%")
        }
        val base = listOf("_display_name", "date_added", "mime_type")
        val extra = when {
            api >= 30 -> listOf("owner_package_name", "is_pending", "is_trashed")
            api >= 29 -> listOf("is_pending")
            else -> emptyList()
        }
        val context = currentCoroutineContext()
        return try {
            suspend fun read(columns: List<String>, includePending: Boolean): MediaDirectory =
                cancellableRead { signal ->
                    val hints = HashMap<String, MediaHint>()
                    val lifecycle = HashMap<String, LifecycleEvidence>()
                    val options = arguments(where, args)
                    var target = uri
                    // Default MediaStore queries filter unfinished and trashed rows out.
                    // Ask for permitted rows only, prioritising them before the memory cap.
                    if (includePending && Build.VERSION.SDK_INT >= 30) {
                        options.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
                        options.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
                        options.putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, "is_pending DESC, is_trashed DESC")
                    } else if (includePending && Build.VERSION.SDK_INT >= 29) {
                        target = MediaStore.setIncludePending(uri)
                        options.putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, "is_pending DESC")
                    }
                    query(target, columns.toTypedArray(), options, signal)?.use { c ->
                        val owner = c.getColumnIndex("owner_package_name")
                        val pending = c.getColumnIndex("is_pending")
                        val trashed = c.getColumnIndex("is_trashed")
                        while (c.moveToNext()) {
                            context.ensureActive()
                            val name = c.getString(0) ?: continue
                            if (name.isEmpty() || '/' in name || name in hints) continue
                            val addedSeconds = c.getLong(1)
                            val writing = c.flag(pending)
                            val recycle = c.flag(trashed)
                            if (writing != null || recycle != null) {
                                lifecycle[name] = LifecycleEvidence(writing, recycle)
                            }
                            hints[name] = MediaHint(
                                added = if (addedSeconds in 1..253402300799L) addedSeconds * 1000 else 0,
                                owner = if (owner >= 0) c.getString(owner) else null,
                                pending = writing == true,
                                trashed = recycle == true,
                                mime = c.getString(2)?.lowercase(Locale.ROOT)
                            )
                            if (hints.size >= 8192) break
                        }
                    }
                    MediaDirectory(hints, lifecycle)
                }
            try {
                read(base + extra, includePending = true)
            } catch (unsupported: RuntimeException) {
                if (unsupported !is IllegalArgumentException && unsupported !is UnsupportedOperationException) {
                    throw unsupported
                }
                context.ensureActive()
                if (extra.isEmpty()) return MediaDirectory()
                try {
                    // Some OEM providers accept these columns but reject lifecycle arguments.
                    read(base + extra, includePending = false)
                } catch (error: RuntimeException) {
                    if (error !is IllegalArgumentException && error !is UnsupportedOperationException) throw error
                    context.ensureActive()
                    read(base, includePending = false)
                }
            }
        } catch (ex: CancellationException) {
            throw ex
        } catch (_: RuntimeException) {
            context.ensureActive()
            MediaDirectory()
        }
    }

    /** Get the parents of recent media events, never the contents or names for logging. */
    @Suppress("DEPRECATION")
    suspend fun changedParents(volume: Volume, since: Long, onIncomplete: () -> Unit = {}): Set<File> {
        val result = linkedSetOf<File>()
        val uri = MediaStore.Files.getContentUri(volume.mediaName)
        val stamp = (since / 1000 - 2).coerceAtLeast(0).toString()
        val relative = Build.VERSION.SDK_INT >= 29
        val field = if (relative) "relative_path" else "_data"
        val context = currentCoroutineContext()
        try {
            cancellableRead { signal ->
                val options = arguments("date_added >= ? OR date_modified >= ?", arrayOf(stamp, stamp))
                options.putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, "date_added DESC")
                val cursor = query(uri, arrayOf(field), options, signal) ?: return@cancellableRead onIncomplete()
                cursor.use { c ->
                    var rows = 0
                    while (rows++ < 2048 && result.size < 96 && c.moveToNext()) {
                        context.ensureActive()
                        val path = c.getString(0) ?: continue
                        mediaParent(volume, path, relative)?.let(result::add)
                    }
                    // A bounded query is still useful for prioritization. It must not
                    // authorize a fast resume of any directory it may have omitted.
                    if (rows > 2048 || result.size >= 96) onIncomplete()
                }
            }
        } catch (ex: CancellationException) {
            throw ex
        } catch (_: RuntimeException) {
            context.ensureActive()
            onIncomplete()
        }
        return result
    }

    private fun Cursor.flag(column: Int): Boolean? =
        if (column < 0 || isNull(column)) null else getInt(column) == 1
}
