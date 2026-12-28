package com.wangfind.android.ops

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import java.util.concurrent.CancellationException

/** A verified destination was published. Never replay this as a pre-write name conflict. */
class PublishedMoveException internal constructor(val destination: File, cause: Exception) :
    IOException("目标已写入，但移动未完成。请核对原位置、目标与回收站。", cause)

class PublishedMoveCancellation internal constructor(val destination: File, cause: CancellationException) :
    CancellationException("已停止，目标曾写入。请核对原位置、目标与回收站。") {
    init { initCause(cause) }
}

/**
 * Blocking local operations. Supply one canonical path per currently authorized volume and an
 * app-private recovery directory. Run on an I/O dispatcher. Cancellation is cooperative.
 * Existing destinations always conflict. Callers may ask the user to pick a different name.
 */
class FileOps(
    roots: List<File>,
    privateDir: File,
    private val progress: (OpProgress) -> Unit = {},
    private val cancelled: () -> Boolean = { false }
) {
    private val fs = SafeFiles(roots, privateDir)
    private val trashBox = TrashBox(fs)
    private val archives = ZipFiles(fs)

    /** Receives only committed regular files, never tentative staging or rollback paths. */
    internal fun onPublished(listener: (File, BasicFileAttributes) -> Unit) = apply { fs.listener = listener }

    private fun task() = OpTask(progress, cancelled).also { it.check() }
    private fun <T> write(operation: (OpTask) -> T): T = synchronized(writeLock) { operation(task()) }

    fun checked(file: File): File = fs.existing(file).toFile()

    fun create(parent: File, name: String, directory: Boolean): File = write {
        val target = fs.target(parent, name)
        if (directory) Files.createDirectory(target) else {
            Files.createFile(target)
            fs.announce(target)
        }
        target.toFile()
    }

    fun rename(source: File, name: String): File = batchRename(linkedMapOf(source to name)).single()

    /** Existing names (including cycles) conflict. Rollback never replaces a newly appeared file. */
    fun batchRename(replacements: Map<File, String>): List<File> = write { job ->
        val names = mutableSetOf<Pair<Path, String>>()
        val parents = mutableMapOf<Path, SafeFiles.Parent>()
        val changes = replacements.map { (file, name) ->
            job.check()
            val from = fs.source(file)
            val target = fs.target(from.parent.toFile(), name)
            parents.getOrPut(from.parent) { fs.parentOf(target) }
            ensure(names.add(from.parent to name.lowercase(Locale.ROOT)), "有多个文件使用相同的新名称")
            Triple(from, target, from.stat())
        }
        val sources = changes.map { it.first }.toSet()
        for ((path, _) in changes) {
            var p: Path? = path.parent
            while (p != null) {
                ensure(p !in sources, "不能同时重命名文件夹及其子项")
                p = p.parent
            }
        }
        val done = mutableListOf<Triple<Path, Path, BasicFileAttributes>>()
        try {
            for (change in changes) {
                job.check()
                val (source, target, before) = change
                fs.publish(fs.source(source.toFile()), target, before, parents.getValue(source.parent))
                done.add(change)
                job.advance(target.fileName.toString(), complete = true)
            }
        } catch (e: Exception) {
            for ((from, to, before) in done.asReversed()) {
                try {
                    val current = fs.source(to.toFile())
                    fs.publish(current, from, before, parents.getValue(from.parent))
                } catch (rollback: Exception) {
                    e.addSuppressed(rollback)
                }
            }
            throw e
        }
        // Delay all notifications until the entire rename has passed its rollback window.
        for ((_, target, before) in changes) fs.announce(target, before)
        changes.map { it.second.toFile() }
    }

    fun copy(source: File, destination: File, newName: String = source.name): File =
        transfer(source, destination, newName, moving = false)

    fun move(source: File, destination: File, newName: String = source.name): File =
        transfer(source, destination, newName, moving = true)

    private fun transfer(source: File, destination: File, name: String, moving: Boolean): File =
        write { job ->
            val from = fs.source(source)
            val target = fs.target(destination, name)
            fs.rejectRecursiveTarget(from, target)
            val before = from.stat()
            val origin = fs.parentOf(from)
            val parent = fs.parentOf(target)
            if (moving && fs.sameVolume(from, target.parent)) {
                job.check()
                fs.requireParent(from, origin)
                fs.publish(fs.source(source), target, before, parent)
                fs.announce(target, before)
                return@write target.toFile()
            }
            val inventory = if (moving) TreeInventory(from) else null
            fs.stage(target, job, parent = parent, afterPublish = { tree ->
                if (moving) {
                    try {
                        ensure(before.matches(fs.check(from).stat()), "已完成复制，原文件已变化并保留")
                        val selected = inventory?.finish()
                        trashBox.put(from, job, selected) {
                            // Recheck both sides, including an equal-length edit with a restored mtime.
                            tree.verify(job, from, original = true)
                            val published = if (before.isDirectory) TreeInventory(target) else null
                            tree.verify(job, target, inventory = published)
                            if (published != null) {
                                // Hashing the last file can take minutes. Recheck both trees for
                                // late arrivals and replacements, which need not touch either root.
                                ensure(fs.treeMetadata(from, job) == selected, "源目录已变化，已保留原文件")
                                ensure(fs.treeMetadata(target, job) == published.finish(), "目标目录已变化，已保留原文件")
                            }
                            fs.requireParent(target, parent)
                            fs.requireParent(from, origin)
                        }
                    } catch (stop: CancellationException) {
                        throw PublishedMoveCancellation(target.toFile(), stop)
                    } catch (failure: Exception) {
                        // In particular, an occupied private recovery path is not a collision
                        // with the selected destination. No automatic cleanup of either side.
                        throw PublishedMoveException(target.toFile(), failure)
                    }
                }
            }) { tree ->
                val staged = tree.root
                fs.requireParent(from, origin)
                ensure(before.matches(fs.check(from).stat()), "源文件已变化，请重试")
                job.walk(from) { sourcePath, attr ->
                    fs.check(sourcePath)
                    inventory?.add(sourcePath, attr)
                    val output = staged.resolve(from.relativize(sourcePath))
                    fs.check(output.parent, internal = true)
                    val fileName = sourcePath.fileName.toString()
                    if (attr.isDirectory) {
                        tree.directory(output)
                        job.advance(fileName, complete = true)
                    } else {
                        sourcePath.openInput().use { job.copyInto(it, tree, output, fileName, attr.size()) }
                        ensure(attr.matches(fs.check(sourcePath).stat()), "源文件已变化，已停止复制")
                    }
                }
                // Metadata alone cannot detect an in-place edit with a restored timestamp.
                // Copies, just like moves, must not publish bytes from two different revisions.
                tree.verify(job, from, original = true)
                fs.requireParent(from, origin)
                ensure(before.matches(fs.check(from).stat()), "源文件已变化，请重试")
            }
        }

    /** The caller owns input, even on cancellation. */
    fun importStream(input: InputStream, destination: File, name: String): File = write { job ->
        fs.stage(fs.target(destination, name), job) { job.copyInto(input, it, it.root, name) }
    }

    /**
     * The resolver stream belongs to this call. Provider EOF alone is insufficient when SIZE
     * was declared, or when close reports an error. Both must succeed before publication.
     * Opening the provider can itself block or change the chosen volume. Revalidate before
     * creating any staging directory and after relinquishing the provider handle.
     */
    internal fun importDocument(
        input: InputStream, destination: File, name: String, expectedSize: Long?, validate: () -> Unit
    ): File {
        var consumed = false
        try {
            return write { job ->
                validate()
                fs.stage(fs.target(destination, name), job) { tree ->
                    consumed = true
                    input.use { job.copyInto(it, tree, tree.root, name, expectedSize) }
                    job.check()
                    validate()
                }
            }
        } finally {
            if (!consumed) input.close()
        }
    }

    fun trash(source: File): TrashEntry = write { trashBox.put(fs.source(source), it) }
    fun listTrash(): List<TrashEntry> = trashBox.list(task())
    fun restore(id: String, newName: String? = null, destination: File? = null): File =
        write { trashBox.restore(id, newName, destination, it) }
    internal fun preflightPurge(id: String): TrashEntry = write { trashBox.preflightPurge(id, it) }
    fun purge(id: String) = write { trashBox.purge(id, it) }
    fun size(source: File): Long = fs.visibleSize(fs.existing(source), task())

    fun zip(sources: List<File>, destination: File, name: String): File =
        write { archives.pack(sources, destination, name, it) }
    fun unzip(archive: File, destination: File, name: String = archive.nameWithoutExtension): File =
        write { archives.unpack(archive, destination, name, it) }
    fun listArchive(archive: File, limit: Int = 2000): List<ArchiveItem> =
        archives.list(archive, limit, task())

    private companion object {
        val writeLock = Any()
    }
}

internal fun SafeFiles.rejectRecursiveTarget(source: Path, target: Path) {
    if (!source.stat().isDirectory) return
    var node = target.parent
    while (node != null) {
        ensure(!Files.isSameFile(source, node), "不能将文件夹放入自身或子文件夹")
        if (node == root(target)) break
        node = node.parent
    }
}
