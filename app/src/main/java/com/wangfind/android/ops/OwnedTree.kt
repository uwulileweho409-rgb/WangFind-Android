package com.wangfind.android.ops

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.DELETE_ON_CLOSE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.UUID

/**
 * Record only nodes created here or explicitly selected for permanent deletion. Never
 * enumerate a working directory to decide what may be deleted. The reverse creation
 * order lets Files.delete reject any directory containing an unrecognised new child.
 *
 * Keep one page in memory, spilling older pages to an unlinked private file. Large
 * copies do not require an in-memory path list proportional to the entire source.
 */
internal class OwnedTree(private val fs: SafeFiles, val root: Path) : Closeable {
    private data class Claim(
        val relative: String,
        val key: String,
        val size: Long,
        val modified: String,
        val digest: ByteArray?
    ) {
        fun matches(attrs: BasicFileAttributes) =
            key == attrs.fileKey()?.toString().orEmpty() &&
                if (size == -1L) attrs.isDirectory
                else attrs.isRegularFile && attrs.size() == size && attrs.lastModifiedTime().toString() == modified
    }

    private val claims = ArrayList<Claim>(PAGE)
    // Only completed writes are eligible. Do not walk the destination after publication:
    // unrelated files can appear there, and the full journal may span millions of entries.
    private val notifications = ArrayList<Pair<Path, BasicFileAttributes>>()
    private var channel: FileChannel? = null
    private var saved = 0L
    private var count = 0L
    private var changedContents = false

    private fun spill() {
        val journal = channel ?: run {
            Files.createDirectories(fs.receipts)
            val path = fs.receipts.resolve("operation-" + UUID.randomUUID())
            FileChannel.open(path, READ, WRITE, CREATE_NEW, DELETE_ON_CLOSE, NOFOLLOW_LINKS)
                .also { channel = it }
        }
        val page = ByteArrayOutputStream()
        DataOutputStream(page).use { stream ->
            for (item in claims) {
                stream.writeUTF(item.relative)
                stream.writeUTF(item.key)
                stream.writeLong(item.size)
                stream.writeUTF(item.modified)
                stream.writeBoolean(item.digest != null)
                if (item.digest != null) stream.write(item.digest)
            }
            stream.writeInt(page.size())
        }
        val buffer = ByteBuffer.wrap(page.toByteArray())
        journal.position(saved)
        while (buffer.hasRemaining()) ensure(journal.write(buffer) > 0, "操作日志写入失败")
        saved = journal.position()
        claims.clear()
    }

    private fun reverse(action: (Claim) -> Unit) {
        claims.asReversed().forEach(action)
        val journal = channel ?: return
        fun read(position: Long, length: Int): ByteBuffer {
            ensure(position >= 0 && length in 1..MAX_PAGE, "操作日志已损坏")
            val buffer = ByteBuffer.allocate(length)
            journal.position(position)
            while (buffer.hasRemaining()) ensure(journal.read(buffer) > 0, "操作日志读取失败")
            return ByteBuffer.wrap(buffer.array())
        }
        var end = saved
        while (end > 0) {
            val size = read(end - 4, 4).int
            end -= 4L + size
            val bytes = read(end, size).array()
            val page = ArrayList<Claim>(PAGE)
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                repeat(PAGE) {
                    page.add(Claim(input.readUTF(), input.readUTF(), input.readLong(), input.readUTF(),
                        if (input.readBoolean()) ByteArray(32).also { input.readFully(it) } else null))
                }
                ensure(input.read() == -1, "操作日志已损坏")
            }
            page.asReversed().forEach(action)
        }
    }

    fun record(path: Path, attrs: BasicFileAttributes, digest: ByteArray? = null) {
        ensure(path.startsWith(root) && path == path.normalize() &&
            (attrs.isDirectory || attrs.isRegularFile), "操作目录已变化")
        if (claims.size == PAGE) spill()
        claims.add(Claim(
            root.relativize(path).toString(), attrs.fileKey()?.toString().orEmpty(),
            if (attrs.isDirectory) -1 else attrs.size(),
            if (attrs.isDirectory) "" else attrs.lastModifiedTime().toString(), digest
        ))
        if (fs.listener != null && digest != null && attrs.isRegularFile && attrs.fileKey() != null &&
            notifications.size < MAX_NOTIFICATIONS) {
            notifications.add(root.relativize(path) to attrs)
        }
        count++
    }

    fun announce(base: Path) {
        for ((relative, attrs) in notifications) fs.announce(base.resolve(relative), attrs)
    }

    fun directory(path: Path) {
        Files.createDirectory(path)
        record(path, path.stat())
    }

    fun <T> write(path: Path, block: (OutputStream) -> T): T {
        val digest = MessageDigest.getInstance("SHA-256")
        var created: BasicFileAttributes? = null
        val result = try {
            path.writeNew { stream ->
                created = path.stat()
                // ZIP closes its output. The owner still needs to force and close the channel.
                val output = object : DigestOutputStream(stream, digest) {
                    override fun close() = flush()
                }
                block(output).also { output.flush() }
            }
        } catch (failure: Exception) {
            // Keep only the digest of bytes accepted by the original output stream. Reading
            // the path here would treat a replacement or another writer's bytes as our own.
            try {
                val key = created?.fileKey()
                if (key != null) {
                    val current = fs.check(path, internal = true).stat()
                    if (current.isRegularFile && key == current.fileKey()) record(path, current, digest.digest())
                }
            } catch (uncertain: Exception) {
                failure.addSuppressed(uncertain)
            }
            throw failure
        }
        val current = fs.check(path, internal = true).stat()
        ensure(current.isRegularFile && created?.fileKey() == current.fileKey(), "临时文件已被替换")
        record(path, current, digest.digest())
        return result
    }

    private fun resolve(base: Path, relative: String): Path {
        val node = if (relative.isEmpty()) base else base.resolve(relative)
        ensure(node.startsWith(base) && node == node.normalize(), "操作日志路径已损坏")
        return fs.check(node, internal = true)
    }

    /** Check all names, not just the parent timestamp. Hash after progress callbacks. */
    fun verify(
        task: OpTask, base: Path = root, original: Boolean = false, inventory: TreeInventory? = null,
        verifyInput: () -> Unit = {}
    ): BasicFileAttributes {
        val before = fs.check(base, internal = base == root).stat()
        val staged = if (base == root && before.isDirectory) TreeInventory(base) else null
        var seen = 0L
        task.walk(base) { node, attrs ->
            staged?.add(node, attrs)
            inventory?.add(node, attrs)
            seen++
        }
        ensure(seen == count, "目标目录已变化，请核对文件")
        reverse { claim ->
            val node = resolve(base, claim.relative)
            val current = node.stat()
            if (original) {
                // A source belongs to another filesystem. Compare the bytes written to the
                // digest from that source, without requiring destination and source keys to agree.
                ensure(if (claim.size < 0) current.isDirectory
                    else current.isRegularFile && current.size() == claim.size, "源文件已变化，请核对文件")
            } else {
                ensure(claim.matches(current), "目标内容已变化，请核对文件")
            }
            if (claim.size >= 0) {
                val expected = claim.digest ?: throw IOException("文件写入尚未完成")
                if (!expected.contentEquals(task.hash(node))) {
                    if (base == root) changedContents = true
                    throw IOException("写入校验失败，已保留原文件")
                }
                ensure(current.matches(resolve(base, claim.relative).stat()), "校验期间文件已变化")
            }
        }
        // A large input directory can take time to verify. Do it after hashing output
        // bytes but before the final check for changes to the staged tree.
        verifyInput()
        if (staged != null) {
            ensure(fs.treeMetadata(base, task, internal = true) == staged.finish(),
                "临时文件夹已变化，已停止写入，请核对后重试")
        }
        ensure(before.matches(fs.check(base, internal = true).stat()), "目标已变化，请核对文件")
        return before
    }

    /** No fall-through to recursive cleanup, even if a key is unavailable on this provider. */
    fun erase(task: OpTask?, onRootDeleted: () -> Unit = {}, beforeDelete: () -> Unit = {}) {
        val temporary = root.fileName.toString() == "output" &&
            root.parent.fileName.toString().startsWith(WORK) && task == null
        val permanent = root.fileName.toString() == "data" &&
            root.parent.parent == fs.root(root).resolve(TRASH) && task != null
        ensure(!changedContents && (temporary || permanent), "拒绝删除此路径")
        // Cancelled business work cannot approve deletion. Independently compare each
        // completed or partial staged file against the bytes this write actually accepted.
        val reader = task ?: OpTask({}, { false })
        reverse { claim ->
            task?.check()
            val node = resolve(root, claim.relative)
            ensure(claim.key.isNotEmpty() && claim.matches(node.stat()), "对象已变化，停止清理")
            // Run the potentially blocking receipt and access callbacks before reading the
            // final digest. A writer may have preserved both the size and the timestamp.
            // The live grant callback may block. Verify it before the receipt and
            // digest, then once more after a long final content pass.
            task?.commitCheck()
            beforeDelete()
            task?.check()
            ensure(claim.matches(resolve(root, claim.relative).stat()), "对象已变化，停止清理")
            var finalStamp: java.nio.file.attribute.FileTime? = null
            if (claim.size >= 0L) {
                // This extra detector never replaces the required second digest.
                // Some weak providers lack the Unix view; ordinary dual-read safety
                // remains in effect there. Once captured, a lost/changed value fails.
                if (permanent) finalStamp = optionalChangeTime(node)
                val digest = claim.digest ?: throw IOException("缺少内容校验，无法删除")
                ensure(digest.contentEquals(reader.hash(node)), "文件内容已变化，请先还原并核对")
                // Hashing a large file may take time. Recheck the live grant, then
                // the very same bin slot and both original receipt byte strings.
                task?.commitCheck()
                beforeDelete()
                // The final receipt reads can block after the last hash checkpoint.
                // Honour a pending stop or permission change before irreversible removal.
                task?.check()
            }
            ensure(claim.matches(resolve(root, claim.relative).stat()), "对象已变化，停止清理")
            if (finalStamp != null) ensure(finalStamp == preciseUnixChangeTime(
                    resolve(root, claim.relative), singleLink = false), "文件内容已变化，请先还原并核对")
            task?.check()
            Files.delete(node)
            // A final progress callback may cancel after unlink. Publish completed
            // payload removal before it can turn this into an incomplete UI result.
            if (node == root) onRootDeleted()
            task?.advance(node.fileName.toString(), complete = true)
        }
    }

    override fun close() {
        try {
            channel?.close()
        } catch (_: IOException) {
            // The journal was opened DELETE_ON_CLOSE and never owns a user payload.
        }
    }

    private companion object {
        const val MAX_NOTIFICATIONS = 128
        const val PAGE = 256
        const val MAX_PAGE = 4 * 1024 * 1024
    }
}
