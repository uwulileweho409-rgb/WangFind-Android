package com.wangfind.android.storage

import android.content.ContentResolver
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.provider.MediaStore
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * A scan can change a MediaStore pending row on some devices. Never ask for an
 * unrelated row, never update provider flags, and fail closed on missing evidence.
 */
internal class PublicationPolicy(private val owner: String, private val query: MediaQuery) {
    @Suppress("DEPRECATION")
    suspend fun allowed(volume: Volume, files: List<File>): Set<File> {
        if (files.isEmpty() || files.size > MAX_BATCH) return emptySet()
        if (Build.VERSION.SDK_INT < 29) return files.toSet()
        val args = mutableListOf<String>()
        fun relative(folder: File) = folder.path.removePrefix(volume.root).trim('/').let {
            if (it.isEmpty()) "" else "$it/"
        }
        val groups = files.groupBy { relative(requireNotNull(it.parentFile)) }
        val clause = groups.entries.joinToString(" OR ") { (parent, names) ->
            val where = if (parent.isEmpty()) "(relative_path IS NULL OR relative_path='')" else {
                args.add(parent)
                "relative_path COLLATE NOCASE=?"
            }
            args.addAll(names.map { it.name })
            "($where AND _display_name COLLATE NOCASE IN (" + names.joinToString(",") { "?" } + "))"
        }
        val projection = mutableListOf("relative_path", "_display_name", "is_pending", "owner_package_name")
        val options = Bundle().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, clause)
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args.toTypedArray())
        }
        val uri = MediaStore.Files.getContentUri(volume.mediaName)
        val target = if (Build.VERSION.SDK_INT >= 30) {
            projection.add("is_trashed")
            options.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            options.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
            uri
        } else MediaStore.setIncludePending(uri)

        fun key(parent: String, name: String) =
            (parent.trim('/') + "/" + name).lowercase(Locale.ROOT)
        val wanted = files.groupBy { key(relative(requireNotNull(it.parentFile)), it.name) }
        return suspendCancellableCoroutine { continuation ->
            val signal = CancellationSignal()
            continuation.invokeOnCancellation { signal.cancel() }
            val approved = try {
                val result = files.toMutableSet()
                query(target, projection.toTypedArray(), options, signal)?.use { cursor ->
                    val parent = cursor.getColumnIndexOrThrow("relative_path")
                    val name = cursor.getColumnIndexOrThrow("_display_name")
                    val pending = cursor.getColumnIndexOrThrow("is_pending")
                    val source = cursor.getColumnIndexOrThrow("owner_package_name")
                    val trash = if (Build.VERSION.SDK_INT >= 30) cursor.getColumnIndexOrThrow("is_trashed") else -1
                    var count = 0
                    while (cursor.moveToNext()) {
                        signal.throwIfCanceled()
                        // Unexpected rows may mean an OEM ignored the selection. No broad fallback.
                        if (++count > MAX_BATCH * 4 || cursor.isNull(name)) return@use emptySet<File>()
                        val matches = wanted[key(cursor.getString(parent).orEmpty(), cursor.getString(name).orEmpty())]
                            ?: return@use emptySet<File>()
                        val pendingFlag = if (cursor.isNull(pending)) -1 else cursor.getInt(pending)
                        val canPublish = pendingFlag == 0 ||
                            pendingFlag == 1 && owner.isNotBlank() && owner == cursor.getString(source)
                        if (!canPublish || (trash >= 0 && (cursor.isNull(trash) || cursor.getInt(trash) != 0))) {
                            result.removeAll(matches.toSet())
                        }
                    }
                    result
                }.orEmpty()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptySet()
            }
            if (continuation.isActive) continuation.resumeWith(Result.success(approved))
        }
    }

    companion object {
        const val MAX_BATCH = 24
    }
}
