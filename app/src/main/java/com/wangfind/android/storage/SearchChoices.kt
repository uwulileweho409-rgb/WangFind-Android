package com.wangfind.android.storage

import android.content.Context
import com.wangfind.android.WangFind
import java.io.File
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.TreeMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** A path condition is just a query. Its chooser may list only currently readable directories. */
internal class SearchChoices(context: Context, roots: Map<String, String>, private val showHidden: Boolean) {
    data class Choice(val path: String, val label: String)
    data class Page(val items: List<Choice>, val parent: String?, val next: String?)

    private val app = context.applicationContext as WangFind
    private val generation = app.storageGrants.generation
    private val session = generation.value
    private val permitted = roots.keys.toSet()
    // The first IO read binds the chooser to the actual mounted volumes, never a saved path.
    private var initial: List<Volume>? = null

    private fun checkSession() {
        if (generation.value != session) throw SecurityException("文件访问权限已变化")
    }

    private fun current(): List<Volume> {
        checkSession()
        val active = Volumes.list(app).filter { it.root in permitted }
        if (!Volumes.granted(app)) throw SecurityException("请检查文件访问权限")
        checkSession()
        if (active.isEmpty()) throw IOException("没有可访问的存储位置")
        val known = synchronized(this) { initial ?: active.also { initial = it } }
        return active.filter { it in known }.ifEmpty { throw IOException("存储设备已变化") }
    }

    private fun visible(name: String) = (showHidden || !name.startsWith('.')) && !FileFacts.temporary(name)

    private fun folderKey(folder: File, volume: Volume): Any? {
        val relative = folder.path.removePrefix(volume.root).trimStart('/')
        if (relative.isNotEmpty() && !relative.split('/').all(::visible)) throw SecurityException("目录不可选")
        val attrs = Boundaries.checkedAttributes(folder, listOf(volume), allowRoot = true)
        if (!attrs.isDirectory || !folder.canRead()) throw IOException("目录不可用")
        return attrs.fileKey()
    }

    private fun List<Volume>.owner(path: String): Volume =
        singleOrNull { Boundaries.within(path, it.root) } ?: throw SecurityException("目录不在授权范围内")

    /** Open only the selected folder to confirm it is readable. Never enumerate its children. */
    suspend fun checked(path: String): String = withContext(Dispatchers.IO) {
        val volume = current().owner(path)
        val dir = File(path)
        if (path != dir.path) throw SecurityException("目录路径无效")
        val key = folderKey(dir, volume)
        Files.newDirectoryStream(dir.toPath()).use { ensureActive() }
        if (volume != current().owner(path) || key != folderKey(dir, volume)) throw IOException("目录已变化")
        checkSession()
        path
    }

    /** Null means the list of volumes. A cursor is an ordering key only and never grants access. */
    suspend fun directories(
        folder: String? = null, filter: String = "", after: String? = null
    ): Page = withContext(Dispatchers.IO) {
        val active = current()
        val needle = filter.trim()
        val page = TreeMap<String, Choice>(ORDER)
        // A stable sort still needs one pass over names, but rejected names should cost no stat.
        fun candidate(file: File, label: String) =
            label.contains(needle, ignoreCase = true) &&
                (after == null || ORDER.compare(file.path, after) > 0) &&
                (page.size <= PAGE_SIZE || ORDER.compare(file.path, page.lastKey()) < 0)
        fun include(file: File, label: String) {
            page[file.path] = Choice(file.path, label)
            if (page.size > PAGE_SIZE + 1) page.pollLastEntry()
        }

        val parent = if (folder == null) {
            for (volume in active) {
                ensureActive()
                if (!candidate(volume.dir, volume.label)) continue
                folderKey(volume.dir, volume)
                include(volume.dir, volume.label)
            }
            if (current().toSet() != active.toSet()) throw IOException("存储设备已变化")
            null
        } else {
            val dir = File(folder)
            if (folder != dir.path) throw SecurityException("目录路径无效")
            val volume = active.owner(folder)
            val before = folderKey(dir, volume)
            try {
                Files.newDirectoryStream(dir.toPath()).use { stream ->
                    for (path in stream) {
                        ensureActive()
                        checkSession()
                        val file = path.toFile()
                        if (!candidate(file, file.name) || file.parentFile != dir ||
                            Boundaries.skipChild(volume, file) || !visible(file.name)) continue
                        if (Files.isDirectory(path, NOFOLLOW_LINKS) && file.canRead()) include(file, file.name)
                    }
                }
            } catch (error: DirectoryIteratorException) {
                throw error.cause ?: IOException("无法读取目录")
            }
            // Discard the entire page if the parent was replaced, unmounted or redirected.
            if (current().owner(folder) != volume || before != folderKey(dir, volume)) {
                throw IOException("目录已变化")
            }
            dir.parent.takeUnless { dir == volume.dir }
        }
        ensureActive()
        checkSession()
        val items = page.values.take(PAGE_SIZE)
        Page(items, parent, if (page.size > PAGE_SIZE) items.last().path else null)
    }

    private companion object {
        const val PAGE_SIZE = 64
        val ORDER = String.CASE_INSENSITIVE_ORDER.thenBy { it }
    }
}
