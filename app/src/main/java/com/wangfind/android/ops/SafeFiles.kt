package com.wangfind.android.ops

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit

data class OpProgress(val files: Long, val bytes: Long, val name: String)

/**
 * Optional per-queue-ticket counter. A single operation thread owns writes. Sampling
 * happens outside file operations, never in an arbitrary callback at the erase boundary.
 * Transfer progress retains its original meaning: only bytes actually written.
 */
internal class VerificationProgress(private val transfer: (OpProgress) -> Unit) : (OpProgress) -> Unit {
    @Volatile var bytesRead = 0L
        private set
    @Volatile var reading = false
        private set

    override fun invoke(progress: OpProgress) = transfer(progress)

    fun read(count: Int) {
        bytesRead += count
        if (!reading) reading = true
    }

    fun endRead() { reading = false }
}

internal const val TRASH = ".wangfind-trash"
internal const val WORK = ".wangfind-work-"
internal fun reserved(name: String) =
    name.equals(TRASH, ignoreCase = true) || name.startsWith(WORK, ignoreCase = true)

internal fun ensure(ok: Boolean, message: String) {
    if (!ok) throw IOException(message)
}

internal fun safeName(name: String): String {
    ensure(name.isNotBlank() && name != "." && name != ".." &&
        name.none { it == '/' || it == '\\' || it.isISOControl() } &&
        name.toByteArray().size <= 255 && !reserved(name), "名称无效或属于保留目录")
    return name
}

internal fun Path.stat(): BasicFileAttributes =
    Files.readAttributes(this, BasicFileAttributes::class.java, NOFOLLOW_LINKS)

/** Unix providers only; coarse or weak attributes cannot justify a one-read purge. */
internal fun preciseUnixChangeTime(path: Path, singleLink: Boolean = true): FileTime? = try {
    val attrs = Files.readAttributes(path, "unix:ctime,nlink,ino", NOFOLLOW_LINKS)
    (attrs["ctime"] as? FileTime)?.takeIf {
        val links = (attrs["nlink"] as? Number)?.toLong() ?: 0L
        links > 0L && (!singleLink || links == 1L) &&
            ((attrs["ino"] as? Number)?.toLong() ?: 0L) > 0L &&
            it.to(TimeUnit.NANOSECONDS) % 1_000_000L != 0L
    }
} catch (_: UnsupportedOperationException) {
    null
} catch (_: IllegalArgumentException) {
    null
}

/** Optional independent detector for late changes; a later lost/changed sample fails closed. */
internal fun optionalChangeTime(path: Path): FileTime? = try {
    preciseUnixChangeTime(path, singleLink = false)
} catch (_: IOException) {
    null
}

internal fun Path.existsWithoutLinks(): Boolean = try {
    stat()
    true
} catch (_: NoSuchFileException) {
    false
}

internal fun Path.requireAbsent() {
    if (existsWithoutLinks()) throw FileAlreadyExistsException("目标已存在，请另取名称")
}

internal fun Path.openInput(): InputStream = Channels.newInputStream(FileChannel.open(this, READ, NOFOLLOW_LINKS))

internal fun <T> Path.writeNew(write: (OutputStream) -> T): T =
    FileChannel.open(this, WRITE, CREATE_NEW, NOFOLLOW_LINKS).use { channel ->
        val result = write(Channels.newOutputStream(channel))
        channel.force(true)
        result
    }

internal fun BasicFileAttributes.matches(other: BasicFileAttributes) =
    fileKey() == other.fileKey() && size() == other.size() &&
        lastModifiedTime() == other.lastModifiedTime() && isDirectory == other.isDirectory &&
        isRegularFile == other.isRegularFile

/** Every public path is traced from an explicitly configured local root, never from an archive or URI. */
internal class SafeFiles(
    storage: List<File>,
    privateDir: File,
    private val deviceOf: (Path) -> Any? = { Files.getAttribute(it, "unix:dev", NOFOLLOW_LINKS) }
) {
    val roots = storage.map { it.toPath().toAbsolutePath().normalize() }
        .distinct().sortedByDescending { it.nameCount }
    private val privateRoot: Path = privateDir.canonicalFile.toPath()
    val receipts: Path get() {
        ensure(privateRoot.toFile().canonicalFile.toPath() == privateRoot, "应用恢复目录已变化")
        return privateRoot
    }

    init {
        ensure(roots.isNotEmpty() && roots.none { it.parent == null }, "没有可用的用户存储空间")
        ensure(roots.none { root -> roots.any { it != root && root.startsWith(it) } },
            "已授权的存储根目录不能相互嵌套")
        ensure(receipts.parent != null && roots.none { it.startsWith(receipts) || receipts.startsWith(it) },
            "恢复记录须保存在独立的应用私有目录")
    }

    fun root(path: Path): Path = roots.firstOrNull { path.startsWith(it) }
        ?: throw IOException("超出已授权的存储目录")

    private fun androidContainer(path: Path) =
        path.parent == root(path) && path.fileName.toString().equals("Android", true)

    private fun protectedTree(path: Path): Boolean {
        val offset = root(path).nameCount
        if (path.nameCount < offset + 2 || !path.getName(offset).toString().equals("Android", true)) return false
        val folder = path.getName(offset + 1).toString()
        return folder.equals("data", true) || folder.equals("obb", true) || folder.equals("sandbox", true)
    }

    fun requireMutable(path: Path) {
        ensure(roots.none { it.startsWith(path) }, "不能操作存储根目录")
        ensure(!androidContainer(path) && !protectedTree(path), "不能修改 Android 受保护目录")
    }

    fun visibleSize(path: Path, task: OpTask): Long {
        if (path != root(path) && !androidContainer(path)) return task.bytes(path, skipReserved = true)
        var total = 0L
        Files.newDirectoryStream(check(path)).use { children ->
            for (child in children) {
                task.check()
                if (reserved(child.fileName.toString()) || protectedTree(child)) continue
                total = Math.addExact(total, visibleSize(check(child), task))
            }
        }
        return total
    }

    fun check(path: Path, internal: Boolean = false): Path {
        ensure(path.isAbsolute && path == path.normalize(), "路径无效")
        val base = root(path)
        ensure(!protectedTree(path), "Android 受保护目录不可访问")
        ensure(base.stat().isDirectory && base.toRealPath() == base, "存储目录不可用或为符号链接")
        var part = base
        for (i in base.nameCount until path.nameCount) {
            val name = path.getName(i).toString()
            ensure(internal || !reserved(name), "这是望寻的保留目录")
            part = part.resolve(name)
            val attr = part.stat()
            ensure(attr.isDirectory || (part == path && attr.isRegularFile), "不支持符号链接或特殊文件")
        }
        return path
    }

    fun existing(file: File) = check(file.toPath())
    fun source(file: File): Path = existing(file).also(::requireMutable)

    fun target(folder: File, name: String): Path {
        val parent = existing(folder)
        ensure(parent.stat().isDirectory, "目标不是文件夹")
        return parent.resolve(safeName(name)).also {
            requireMutable(it)
            it.requireAbsent()
        }
    }

    /** Folder mtime and size change while staging our own output. Compare object keys instead. */
    data class Parent(val directory: Path, val rootKey: Any?, val folderKey: Any?)

    fun parentOf(target: Path): Parent {
        val directory = check(target.parent)
        val attrs = directory.stat()
        ensure(attrs.isDirectory, "目标不是文件夹")
        return Parent(directory, root(directory).stat().fileKey(), attrs.fileKey())
    }

    fun requireParent(target: Path, expected: Parent) {
        ensure(parentOf(target) == expected, "存储设备或目标文件夹已变化，请重新选择")
    }

    fun sameVolume(source: Path, parent: Path): Boolean {
        if (root(source) != root(parent)) return false
        if (source.parent == parent) return true
        // Android restricts getFileStore(). A device mismatch or missing evidence rules out
        // a plain move. Equal device IDs alone cannot distinguish all bind mounts.
        try {
            val sourceDevice = deviceOf(source)
            if (sourceDevice != null) return sourceDevice == deviceOf(parent)
        } catch (_: UnsupportedOperationException) {
            // The vendor provider has no Unix attribute view.
        } catch (_: IllegalArgumentException) {
            // Non-Unix file system.
        } catch (_: IOException) {
            // Android vendor file systems may restrict advanced attributes.
        }
        return false
    }

    fun publish(
        temp: Path, target: Path, expected: BasicFileAttributes, parent: Parent = parentOf(target)
    ) {
        requireMutable(target)
        requireParent(target, parent)
        ensure(expected.matches(check(temp, internal = true).stat()), "文件已变化，请刷新后重试")
        target.requireAbsent()
        // ATOMIC_MOVE on Unix can replace a concurrent destination. Never request replacement.
        Files.move(temp, target)
    }

    var listener: ((File, BasicFileAttributes) -> Unit)? = null
    // Only queue operations have a prior directory walk from MediaStore readiness.
    var sourceTreeCheck: ((String, String) -> Unit)? = null

    // A later selected item can take time to verify. Bind the exact attributes
    // that the rename transaction or archive plan will continue to rely upon.
    var groupCheck: ((File, BasicFileAttributes) -> Unit)? = null
    fun groupAttributes(path: Path) = path.stat().also { groupCheck?.invoke(path.toFile(), it) }

    /** A downstream scanner failure must never turn a committed operation into a retry. */
    fun announce(target: Path, expected: BasicFileAttributes? = null) {
        val notify = listener ?: return
        try {
            val attrs = expected ?: check(target).stat()
            if (attrs.isRegularFile && attrs.fileKey() != null) notify(target.toFile(), attrs)
        } catch (_: Exception) {
            // Advisory only. The local index reconciles independently.
        }
    }

    /** Only disposable, newly copied bytes enter staging. User originals are never staged here. */
    fun stage(
        target: Path,
        job: OpTask,
        afterPublish: (OwnedTree) -> Unit = {},
        parent: Parent = parentOf(target),
        verifyInput: () -> Unit = {},
        beforePublish: () -> Unit = {},
        build: (OwnedTree) -> Unit
    ): File {
        job.check()
        requireParent(target, parent)
        val work = Files.createDirectory(target.resolveSibling(WORK + UUID.randomUUID()))
        val key = work.stat().fileKey()
        val tree = OwnedTree(this, work.resolve("output"))
        var published = false
        try {
            build(tree)
            // Live grant check before the last blocking verified content pass. A
            // subsequent cancellation is still honoured at the publication boundary.
            job.commitCheck()
            val lateStamp = if (tree.root.stat().isRegularFile) optionalChangeTime(tree.root) else null
            val verified = tree.verify(job, verifyInput = verifyInput)
            beforePublish()
            job.commitCheck()
            ensure(check(work, internal = true).stat().fileKey() == key, "临时文件夹已变化")
            if (lateStamp != null) ensure(lateStamp == preciseUnixChangeTime(
                check(tree.root, internal = true), singleLink = false), "临时文件已变化，已停止写入")
            job.check()
            publish(tree.root, target, verified, parent)
            published = true
            afterPublish(tree)
            // For a cross-volume move, the source must already be safely in the bin.
            tree.announce(target)
            return target.toFile()
        } finally {
            // Never follow a swapped parent, or turn a failed cleanup into a failed published copy.
            try {
                requireParent(target, parent)
                if (key != null && check(work, internal = true).stat().fileKey() == key) {
                    if (!published) tree.erase(null)
                    Files.delete(work)
                }
            } catch (_: IOException) {
                // Unknown children and work on a disconnected volume are left untouched.
            } catch (_: CancellationException) {
                // An interrupted cleanup must preserve uncertain output and the primary failure.
            } catch (_: SecurityException) {
                // A remounted volume must be inspected before cleanup can be attempted again.
            } finally {
                tree.close()
            }
        }
    }
}

internal class OpTask(
    private val progress: (OpProgress) -> Unit,
    private val cancelled: () -> Boolean
) {
    private val buffer by lazy { ByteArray(128 * 1024) }
    private var files = 0L
    private var bytes = 0L
    private var lastProgress = 0L
    private val verification = progress as? VerificationProgress
    private var commitAuthorization: () -> Unit = {}
    internal fun withCommitCheck(validate: () -> Unit) = apply { commitAuthorization = validate }

    /** Re-read live grants at an irreversible boundary, not for every 128 KiB block. */
    fun commitCheck() {
        check()
        commitAuthorization()
        check()
    }

    var hashedBytes = 0L
        private set

    fun check() {
        if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException("已取消")
    }

    fun advance(name: String, count: Int = 0, complete: Boolean = false) {
        bytes += count
        if (complete) files++
        val now = System.nanoTime()
        if (complete || lastProgress == 0L || now - lastProgress > 80_000_000) {
            progress(OpProgress(files, bytes, name))
            lastProgress = now
        }
        check()
    }

    fun pump(
        input: InputStream,
        out: OutputStream?,
        name: String,
        limit: Long = Long.MAX_VALUE,
        digest: MessageDigest? = null
    ): Long {
        var copied = 0L
        while (true) {
            check()
            val n = input.read(buffer)
            if (n < 0) return copied
            ensure(n > 0 && n <= limit - copied, "数据长度异常或超出允许的大小")
            digest?.update(buffer, 0, n)
            out?.write(buffer, 0, n)
            copied += n
            if (out != null) advance(name, n)
            else if (digest != null) {
                hashedBytes += n
                verification?.read(n)
            }
        }
    }

    fun hash(path: Path): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            path.openInput().use { pump(it, null, "", digest = digest) }
        } finally {
            verification?.endRead()
        }
        return digest.digest()
    }

    fun copyInto(
        input: InputStream, tree: OwnedTree, target: Path, name: String, expected: Long? = null
    ) {
        val length = tree.write(target) { out -> pump(input, out, name, expected ?: Long.MAX_VALUE) }
        ensure(expected == null || length == expected, "源文件长度已变化，已保留原文件")
        advance(name, complete = true)
    }

    /** No FOLLOW_LINKS and no unbounded recursion on the Kotlin stack. */
    fun walk(
        start: Path, skipReserved: Boolean = false,
        visit: (Path, BasicFileAttributes) -> Unit
    ) {
        Files.walkFileTree(start, object : SimpleFileVisitor<Path>() {
            private fun enter(path: Path, attrs: BasicFileAttributes): FileVisitResult {
                check()
                if (path != start && reserved(path.fileName.toString())) {
                    if (skipReserved) return FileVisitResult.SKIP_SUBTREE
                    throw IOException("文件夹包含保留目录")
                }
                ensure(attrs.isDirectory || attrs.isRegularFile, "不支持符号链接或特殊文件")
                visit(path, attrs)
                return FileVisitResult.CONTINUE
            }
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes) = enter(dir, attrs)
            override fun visitFile(file: Path, attrs: BasicFileAttributes) = enter(file, attrs)
        })
    }

    fun bytes(path: Path, skipReserved: Boolean = false): Long {
        var sum = 0L
        walk(path, skipReserved) { _, attr ->
            if (attr.isRegularFile) sum = Math.addExact(sum, attr.size())
        }
        return sum
    }
}
