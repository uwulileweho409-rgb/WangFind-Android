package com.wangfind.android.ui

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import com.wangfind.android.model.Entry
import com.wangfind.android.model.UiState
import com.wangfind.android.preview.PreviewReader
import com.wangfind.android.storage.Boundaries
import com.wangfind.android.storage.Volumes
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

private const val EDGE = 192
private const val MAX_INPUT_BYTES = 40L * 1024 * 1024

internal data class ThumbnailKey(
    val root: String,
    val path: String,
    val identity: String,
    val modified: Long,
    val bytes: Long,
)

internal fun Entry.thumbnailKey(): ThumbnailKey? {
    if (dir || pending || kind != "图片" || !mime.startsWith("image/") || mime == "image/svg+xml" ||
        root.isBlank() || !root.startsWith('/') || !path.startsWith("$root/") ||
        identity.isBlank() || modified <= 0 || size !in 1..MAX_INPUT_BYTES) return null
    return ThumbnailKey(root, path, identity, modified, size)
}

private fun ThumbnailKey.matches(stat: StructStat): Boolean {
    if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink != 1L || stat.st_ino <= 0 ||
        identity != "${stat.st_dev}:${stat.st_ino}" || bytes != stat.st_size) return false
    val time = if (Build.VERSION.SDK_INT >= 27) {
        stat.st_mtim.tv_sec * 1000L + stat.st_mtim.tv_nsec / 1_000_000L
    } else stat.st_mtime * 1000L
    return modified == time
}

/** Single grant session, private memory only. Never trust an indexed path as authorization. */
internal class ThumbnailSource(private val app: Context, private val roots: Set<String>) {
    private val permits = Semaphore(2)
    private val volumes by lazy { Volumes.list(app).filter { it.root in roots } }
    private val budget = (Runtime.getRuntime().maxMemory() / 32).coerceIn(1L shl 20, 8L shl 20).toInt()
    private val cache = object : LruCache<ThumbnailKey, Bitmap>(budget) {
        override fun sizeOf(key: ThumbnailKey, value: Bitmap): Int = value.allocationByteCount
    }
    @Volatile private var closed = false

    @Synchronized fun close() {
        closed = true
        cache.evictAll()
    }

    private fun granted(): Boolean {
        if (closed) return false
        if (Volumes.granted(app)) return true
        close()
        return false
    }

    suspend fun read(request: ThumbnailKey): Bitmap? = withContext(Dispatchers.IO) {
        permits.withPermit {
            try {
                currentCoroutineContext().ensureActive()
                if (request.root !in roots || !granted()) return@withPermit null
                val available = volumes.filter { it.root == request.root }
                val file = Boundaries.checked(File(request.path), available, allowRoot = false)
                if (!request.matches(Os.lstat(file.path))) return@withPermit null
                val owner = app.applicationContext as? com.wangfind.android.WangFind ?: return@withPermit null
                owner.readiness.requireReady(file, available)
                cache.get(request)?.let { return@withPermit if (granted()) it else null }
                currentCoroutineContext().ensureActive()
                val bitmap = PreviewReader.readOnly(file, available).use { handle ->
                    val fd = handle.fileDescriptor
                    if (!request.matches(Os.fstat(fd))) return@withPermit null
                    val image = PreviewReader.image(fd, EDGE * EDGE, EDGE).bitmap
                    if (!request.matches(Os.fstat(fd))) return@withPermit null
                    image
                }
                currentCoroutineContext().ensureActive()
                if (!granted() || !request.matches(Os.lstat(Boundaries.checked(file, available, false).path))) {
                    return@withPermit null
                }
                owner.readiness.requireReady(file, available)
                synchronized(this@ThumbnailSource) {
                    if (closed) null else bitmap.also { cache.put(request, it) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: OutOfMemoryError) {
                cache.evictAll()
                null
            } catch (_: Exception) {
                // Media that disappeared, changed or failed decoding keeps its ordinary file icon.
                null
            }
        }
    }
}

private val LocalThumbnails = staticCompositionLocalOf<ThumbnailSource?> { null }

@Composable
internal fun WithThumbnails(state: UiState, content: @Composable () -> Unit) {
    val app = LocalContext.current.applicationContext
    val source = remember(app, state.granted, state.roots) {
        if (state.granted && state.roots.isNotEmpty()) ThumbnailSource(app, state.roots.keys.toSet()) else null
    }
    DisposableEffect(source) { onDispose { source?.close() } }
    CompositionLocalProvider(LocalThumbnails provides source, content = content)
}

@Composable
internal fun ImageThumbnail(entry: Entry) {
    val source = LocalThumbnails.current ?: return
    val request = remember(entry) { entry.thumbnailKey() } ?: return
    key(source, request) {
        var bitmap by remember(source, request) { mutableStateOf<Bitmap?>(null) }
        LaunchedEffect(source, request) { bitmap = source.read(request) }
        bitmap?.let { photo ->
            Image(
                bitmap = photo.asImageBitmap(),
                contentDescription = null,
                modifier = Modifier.fillMaxSize().clip(ShapeTokens.small)
                    .background(MaterialTheme.colorScheme.surfaceContainer),
                contentScale = ContentScale.Crop,
            )
        }
    }
}
