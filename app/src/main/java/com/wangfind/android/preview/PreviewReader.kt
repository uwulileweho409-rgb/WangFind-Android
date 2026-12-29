package com.wangfind.android.preview

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.media.ExifInterface
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import com.wangfind.android.WangFind
import com.wangfind.android.ops.ArchiveItem
import com.wangfind.android.ops.FileOps
import com.wangfind.android.storage.Boundaries
import com.wangfind.android.storage.Facts
import com.wangfind.android.storage.FileFacts
import com.wangfind.android.storage.StaleEntry
import com.wangfind.android.storage.Volume
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal sealed interface Preview {
    data object Loading : Preview
    data class Picture(
        val bitmap: Bitmap,
        val label: String,
        val page: Int = 0,
        val pages: Int = 0
    ) : Preview
    data class TextFile(val data: TextPreview) : Preview
    data class Archive(val items: List<ArchiveItem>, val truncated: Boolean) : Preview
    data class Problem(val message: String, val retry: Boolean = false) : Preview
}

internal object PreviewReader {
    // Bound simultaneous decode allocations and let an in-flight PDF render finish before the next.
    private val decodeLock = Mutex()
    private val budget get() = pixelBudget(Runtime.getRuntime().maxMemory())

    suspend fun read(
        context: Context, path: String, page: Int, target: PreviewTarget? = null
    ): Preview = withContext(Dispatchers.IO) {
        val job = currentCoroutineContext()
        try {
            decodeLock.withLock {
                job.ensureActive()
                if (target == null || target.path != path) throw StaleEntry()
                val app = context.applicationContext as WangFind
                val volumes = target.volumes(app)
                val ops = FileOps(volumes.map { it.dir }, File(context.filesDir, "operations"),
                    cancelled = { !job.isActive })
                val file = ops.checked(Boundaries.checked(File(path), volumes, allowRoot = false))
                app.readiness.requireReady(file, volumes)
                target.check(app, file)
                val format = formatFor(file.name, FileFacts.mime(file.name))
                if ((format == Format.IMAGE || format == Format.PDF) && target.facts.bytes > 160L * 1024 * 1024) {
                    throw PreviewProblem("文件大于 160 MB，请用专用应用打开。")
                }
                fun open() = readOnly(file, volumes, target.facts)
                val result = when (format) {
                    Format.ARCHIVE -> {
                        val items = ops.listArchive(file, MAX_ARCHIVE_ITEMS + 1)
                        Preview.Archive(items.take(MAX_ARCHIVE_ITEMS), items.size > MAX_ARCHIVE_ITEMS)
                    }
                    Format.TEXT -> ParcelFileDescriptor.AutoCloseInputStream(open()).use {
                        Preview.TextFile(decodeText(it))
                    }
                    Format.IMAGE -> open().use { image(it.fileDescriptor) }
                    Format.PDF -> open().use { pdf(it, page) }
                    Format.UNSUPPORTED -> throw PreviewProblem("暂不支持这种文件。请返回并选择「其他应用打开」。")
                }
                job.ensureActive()
                target.check(app, Boundaries.checked(file, target.volumes(app), allowRoot = false))
                result
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (problem: PreviewProblem) {
            Preview.Problem(problem.explanation)
        } catch (_: StaleEntry) {
            Preview.Problem("文件已变化或暂不可用，请返回后重新选择。")
        } catch (_: SecurityException) {
            Preview.Problem("无法访问这个文件。请检查存储授权和文件位置。", retry = true)
        } catch (_: OutOfMemoryError) {
            Preview.Problem("可用内存不足。请关闭其他文件后再试。", retry = true)
        } catch (_: Exception) {
            Preview.Problem("文件可能已移动、损坏或尚未下载完成。", retry = true)
        }
    }

    // O_NONBLOCK also prevents a replaced FIFO from hanging the worker between validation and open.
    internal fun readOnly(file: File, volumes: List<Volume>, expected: Facts? = null): ParcelFileDescriptor {
        val flags = OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or
            (if (android.os.Build.VERSION.SDK_INT >= 27) OsConstants.O_CLOEXEC else 0) or OsConstants.O_NONBLOCK
        val fd = Os.open(file.path, flags, 0)
        try {
            val opened = Os.fstat(fd)
            if (expected != null && Boundaries.facts(opened) != expected) throw StaleEntry()
            val checked = Os.lstat(Boundaries.checked(file, volumes, allowRoot = false).path)
            if (!OsConstants.S_ISREG(opened.st_mode) || opened.st_ino != checked.st_ino ||
                opened.st_dev != checked.st_dev) throw SecurityException()
            return ParcelFileDescriptor.dup(fd)
        } finally {
            Os.close(fd)
        }
    }

    internal fun image(
        fd: FileDescriptor,
        maxPixels: Int = budget,
        side: Int = SIDE_LIMIT
    ): Preview.Picture {
        require(maxPixels in 1..budget && side in 1..SIDE_LIMIT)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFileDescriptor(fd, null, bounds)
        if (side < SIDE_LIMIT && bounds.outWidth.toLong() * bounds.outHeight > 120_000_000L) {
            throw PreviewProblem("图片太大，无法生成缩略图。")
        }
        val sample = imageSample(bounds.outWidth, bounds.outHeight, maxPixels, side)
        val orientation = if (bounds.outMimeType == "image/jpeg") try {
            Os.lseek(fd, 0L, OsConstants.SEEK_SET)
            ExifInterface(fd).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } catch (_: IOException) {
            ExifInterface.ORIENTATION_NORMAL
        } else ExifInterface.ORIENTATION_NORMAL
        Os.lseek(fd, 0L, OsConstants.SEEK_SET)
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inScaled = false
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
        }
        val decoded = BitmapFactory.decodeFileDescriptor(fd, null, options)
            ?: throw PreviewProblem("无法解码图片，格式可能不受当前系统支持。")
        if (decoded.width > side || decoded.height > side ||
            decoded.width.toLong() * decoded.height > maxPixels ||
            decoded.allocationByteCount > maxPixels * 4 + 65_536) {
            decoded.recycle()
            throw PreviewProblem("图片尺寸超出安全预览范围。")
        }
        val matrix = Matrix().apply {
            when (orientation) {
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> setScale(-1f, 1f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> setScale(1f, -1f)
                ExifInterface.ORIENTATION_ROTATE_90 -> setRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> setRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> setRotate(270f)
                ExifInterface.ORIENTATION_TRANSPOSE -> {
                    setRotate(90f)
                    postScale(-1f, 1f)
                }
                ExifInterface.ORIENTATION_TRANSVERSE -> {
                    setRotate(-90f)
                    postScale(-1f, 1f)
                }
                else -> Unit
            }
        }
        val bitmap = if (matrix.isIdentity) decoded else {
            val rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
            if (rotated !== decoded) decoded.recycle()
            rotated
        }
        val note = when {
            bounds.outMimeType == "image/gif" -> " · 静态首帧"
            sample > 1 -> " · 采样预览"
            else -> ""
        }
        return Preview.Picture(bitmap, bounds.outWidth.toString() + " × " + bounds.outHeight + note)
    }

    /** The renderer owns its descriptor and exactly one page at a time. */
    internal fun pdf(descriptor: ParcelFileDescriptor, requested: Int): Preview.Picture {
        try {
            PdfRenderer(descriptor).use { renderer ->
                val pages = renderer.pageCount
                if (pages <= 0) throw PreviewProblem("这份 PDF 没有可显示的页面。")
                val index = requested.coerceIn(0, pages - 1)
                renderer.openPage(index).use { page ->
                    val (width, height) = pdfSize(page.width, page.height, budget)
                    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                    bitmap.eraseColor(Color.WHITE)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    return Preview.Picture(bitmap, "PDF · 共 " + pages + " 页", index, pages)
                }
            }
        } catch (_: SecurityException) {
            throw PreviewProblem("PDF 可能需要密码，请使用支持解锁的应用打开。")
        }
    }
}
