package com.wangfind.android.storage

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.net.Uri
import android.os.FileObserver
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Device observers can deliver CLOSE_WRITE, removal and reuse of a pathname in
 * the same batch. A later mutation invalidates that close. MOVED_TO alone need
 * not signal completion because an open file may move while it is being written.
 */
internal fun watchEvent(
    directory: File, event: Int, relative: String?, desired: Set<String>
): Request? {
    val gone = event and (FileObserver.DELETE_SELF or FileObserver.MOVE_SELF) != 0
    if (!gone && !relative.isNullOrEmpty() && (relative == "." || relative == ".." ||
            '/' in relative || '\u0000' in relative || Boundaries.internal(relative))) return null
    val target = if (gone || relative.isNullOrEmpty()) directory else File(directory, relative)
    val transition = event and (FileObserver.CREATE or FileObserver.MOVED_TO or
        FileObserver.DELETE or FileObserver.MOVED_FROM) != 0
    val closed = !gone && !transition && !relative.isNullOrEmpty() && event and FileObserver.CLOSE_WRITE != 0
    val refresh = gone || transition && (
        target.path in desired || desired.any { it.startsWith(target.path + "/") }
    )
    val parent = if (gone) directory.parentFile ?: directory else directory
    return Request(
        directories = setOf(parent),
        closed = if (closed) setOf(target.path) else emptySet(),
        invalidated = if (closed) emptySet() else setOf(target.path),
        refreshWatches = refresh
    )
}

/** Foreground-only hints. No global recursive FileObserver or background polling. */
internal class ForegroundWatch(
    private val app: Context,
    private val signal: (Request) -> Unit,
    private val volumesChanged: () -> Unit
) {
    private val watchers = ConcurrentHashMap<String, FileObserver>()
    private val obsolete = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var desired = emptySet<String>()
    private var registered = false
    private val media = object : ContentObserver(null) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            signal(Request(media = true))
        }
        override fun onChange(selfChange: Boolean) {
            signal(Request(media = true))
        }
    }
    private val mounts = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) = volumesChanged()
    }

    @Synchronized
    fun update(volumes: List<Volume>, current: File?, extras: Set<File>) {
        val paths = linkedSetOf<File>()
        if (current != null) paths.add(current)
        volumes.forEach { v ->
            paths.add(v.dir)
            for (name in watchNames) paths.add(File(v.dir, name))
        }
        paths.addAll(extras)
        desired = paths.mapTo(linkedSetOf()) { it.path }
        val active = paths.asSequence().filter { f ->
            try {
                Boundaries.checked(f, volumes).isDirectory
            } catch (_: Exception) {
                false
            }
        }.take(MAX_WATCHES).map { it.path }.toSet()
        for (path in watchers.keys.toList()) {
            if (obsolete.remove(path) || path !in active) retire(path)
        }
        for (path in active) {
            if (watchers.containsKey(path)) continue
            val directory = File(path)
            try {
                @Suppress("DEPRECATION")
                val observer = object : FileObserver(path, WATCH_MASK) {
                    override fun onEvent(event: Int, relative: String?) {
                        if (watchers[path] !== this || obsolete.contains(path)) return
                        val hint = watchEvent(directory, event, relative, desired) ?: return
                        if (hint.refreshWatches) {
                            val changed = hint.invalidated.singleOrNull()
                            if (changed != null) {
                                for (watched in watchers.keys) {
                                    if (Boundaries.within(watched, changed)) obsolete.add(watched)
                                }
                            }
                        }
                        signal(hint)
                    }
                }
                obsolete.remove(path)
                watchers[path] = observer
                observer.startWatching()
            } catch (_: RuntimeException) {
                retire(path)
                // An exhausted inotify budget is covered by the other reconciliation paths.
            }
        }

        if (!registered) {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_MEDIA_MOUNTED)
                addAction(Intent.ACTION_MEDIA_EJECT)
                addAction(Intent.ACTION_MEDIA_UNMOUNTED)
                addAction(Intent.ACTION_MEDIA_REMOVED)
                addDataScheme("file")
            }
            // These protected system broadcasts only trigger a fresh StorageManager query.
            ContextCompat.registerReceiver(app, mounts, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            registered = true
            try {
                app.contentResolver.registerContentObserver(
                    MediaStore.Files.getContentUri("external"), true, media
                )
                for (volume in volumes) {
                    if (volume.mediaName != "external") {
                        app.contentResolver.registerContentObserver(
                            MediaStore.Files.getContentUri(volume.mediaName), true, media
                        )
                    }
                }
                for (uri in listOf(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                )) app.contentResolver.registerContentObserver(uri, true, media)
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    app.contentResolver.registerContentObserver(MediaStore.Downloads.EXTERNAL_CONTENT_URI, true, media)
                }
            } catch (_: SecurityException) {
                // Vendors can disable notifications for certain collections.
            } catch (_: IllegalArgumentException) {
                // Some MediaProvider implementations expose only the legacy collection.
            }
        }
    }

    private fun retire(path: String) {
        val previous = watchers.remove(path) ?: return
        try {
            previous.stopWatching()
        } catch (_: RuntimeException) {
            // A detached or replaced volume can already have invalidated this descriptor.
        }
    }

    @Synchronized
    fun stop() {
        desired = emptySet()
        watchers.keys.toList().forEach(::retire)
        obsolete.clear()
        if (registered) {
            registered = false
            try {
                app.contentResolver.unregisterContentObserver(media)
            } catch (_: RuntimeException) {
                // A provider restart can drop a registration before the app resumes.
            }
            try {
                app.unregisterReceiver(mounts)
            } catch (_: RuntimeException) {
                // A missing receiver cannot prevent the other observers from stopping.
            }
        }
    }

    private companion object {
        const val MAX_WATCHES = 72
        const val WATCH_MASK = FileObserver.CREATE or FileObserver.CLOSE_WRITE or FileObserver.MOVED_FROM or
            FileObserver.MOVED_TO or FileObserver.DELETE or FileObserver.DELETE_SELF or FileObserver.MOVE_SELF or
            FileObserver.ATTRIB
    }
}
