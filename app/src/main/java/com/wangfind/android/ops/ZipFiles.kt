package com.wangfind.android.ops

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

data class ArchiveItem(
    val path: String,
    val size: Long,
    val directory: Boolean,
    val packedSize: Long = -1,
    val modified: Long = 0,
    val crc: Long = -1,
    val method: Int = -1
)

internal class ArchiveRuleException(message: String) : IOException(message)

private fun requireZip(ok: Boolean, message: String) {
    if (!ok) throw ArchiveRuleException(message)
}

internal data class ZipLimits(
    val entries: Int = 50_000,
    val bytes: Long = 8L * 1024 * 1024 * 1024,
    val depth: Int = 128,
    val nameChars: Long = minOf(8_000_000L, Runtime.getRuntime().maxMemory() / 32)
)

internal class ZipFiles(private val fs: SafeFiles, private val limits: ZipLimits = ZipLimits()) {
    private fun validate(name: String): List<String> {
        val path = name.removeSuffix("/")
        requireZip(path.isNotEmpty() && !path.startsWith('/') && '\\' !in path &&
            path.getOrNull(1) != ':' && path.toByteArray().size <= 4096, "ZIP 条目路径不安全")
        val parts = path.split('/')
        requireZip(parts.size <= limits.depth, "ZIP 层级过深")
        try {
            parts.forEach { safeName(it) }
        } catch (_: IOException) {
            throw ArchiveRuleException("ZIP 中包含不安全的名称")
        }
        return parts
    }

    private data class Name(val spelling: String, val directory: Boolean, var explicit: Boolean)

    /** A missing parent directory is still a name. Reject aliases such as A/x and a/y,
     * files occupying a parent path, and Unicode-equivalent duplicates before publishing. */
    private inner class Names {
        private val known = HashMap<String, Name>()
        private var chars = 0L
        var entries = 0
            private set

        fun add(name: String): List<String> {
            val parts = validate(name)
            var end = -1
            for ((i, part) in parts.withIndex()) {
                end += 1 + part.length
                val path = name.substring(0, end)
                val key = Normalizer.normalize(path, Normalizer.Form.NFC).lowercase(Locale.ROOT)
                val last = i == parts.lastIndex
                val directory = !last || name.endsWith('/')
                val previous = known[key]
                if (previous == null) {
                    chars += path.length
                    requireZip(chars <= limits.nameChars, "ZIP 内部路径总长超过可用内存限制")
                    requireZip(known.size < limits.entries, "ZIP 展开后条目过多")
                    known[key] = Name(path, directory, last)
                } else {
                    requireZip(previous.spelling == path && previous.directory && directory &&
                        !(last && previous.explicit), "ZIP 内包含同名或冲突条目")
                    if (last) previous.explicit = true
                }
            }
            entries++
            return parts
        }
    }

    // Check the end record before ZipFile allocates its central-directory structures.
    private fun preflight(path: Path) {
        val tail = FileChannel.open(path, READ, NOFOLLOW_LINKS).use { channel ->
            val length = minOf(channel.size(), 65_557L).toInt()
            val buffer = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN)
            channel.position(channel.size() - length)
            while (buffer.hasRemaining()) ensure(channel.read(buffer) > 0, "ZIP 读取中断")
            buffer
        }
        fun u16(i: Int) = tail.getShort(i).toInt() and 0xffff
        for (i in tail.capacity() - 22 downTo 0) {
            if (tail.getInt(i) != 0x06054b50 || i + 22 + u16(i + 20) != tail.capacity()) continue
            requireZip(u16(i + 4) == 0 && u16(i + 6) == 0 && u16(i + 8) == u16(i + 10),
                "暂不支持分卷 ZIP")
            val bytes = tail.getInt(i + 12).toLong() and 0xffffffffL
            val records = u16(i + 10)
            requireZip(records <= limits.entries && bytes <= 32L * 1024 * 1024, "ZIP 目录过大")
            requireZip(bytes >= records * 46L, "ZIP 目录记录不完整")
            return
        }
        throw ArchiveRuleException("ZIP 文件不完整")
    }

    private fun <T> open(archive: File, body: (ZipFile) -> T): T {
        val path = fs.source(archive)
        val before = path.stat()
        ensure(before.isRegularFile, "请选择 ZIP 文件")
        preflight(path)
        val result = ZipFile(fs.check(path).toFile()).use {
            ensure(it.size() <= limits.entries, "ZIP 条目过多")
            body(it)
        }
        ensure(before.matches(fs.check(path).stat()), "ZIP 在读取期间发生变化")
        return result
    }

    fun list(archive: File, limit: Int, task: OpTask): List<ArchiveItem> = open(archive) { zip ->
        val items = mutableListOf<ArchiveItem>()
        val entries = zip.entries()
        val names = Names()
        var total = 0L
        // Even a one-row preview must detect a conflicting or unsafe entry at the end.
        while (entries.hasMoreElements()) {
            task.check()
            val entry = entries.nextElement()
            names.add(entry.name)
            requireZip(entry.size in 0L..(limits.bytes - total), "ZIP 声明的展开体积过大")
            requireZip(!entry.isDirectory || entry.size == 0L, "ZIP 目录数据无效")
            total += entry.size
            if (items.size < limit) {
                items += ArchiveItem(entry.name, entry.size, entry.isDirectory, entry.compressedSize,
                    entry.time.coerceAtLeast(0), entry.crc, entry.method)
            }
        }
        items
    }

    private data class Input(val path: Path, val attrs: BasicFileAttributes, val stamp: String)
    private data class Plan(val inputs: List<Input>, val entries: Int, val bytes: Long)

    private fun snapshot(
        root: Path, expected: BasicFileAttributes, task: OpTask,
        visit: (Path, BasicFileAttributes, String) -> Unit
    ): String {
        ensure(expected.matches(fs.check(root).stat()), "压缩源文件已变化")
        val inventory = TreeInventory(root)
        task.walk(root) { path, attr ->
            ensure(attr.matches(fs.check(path).stat()), "压缩源文件已变化")
            inventory.add(path, attr)
            val name = root.parent.relativize(path).toString() + if (attr.isDirectory) "/" else ""
            visit(path, attr, name)
        }
        ensure(expected.matches(fs.check(root).stat()), "压缩源文件已变化")
        return inventory.finish()
    }

    // Bind every selected object and descendant before writing. Names is released when
    // preflight ends. Only one metadata digest per selected root survives into compression.
    private fun plan(sources: List<File>, target: Path, task: OpTask): Plan {
        requireZip(sources.size <= limits.entries, "ZIP 条目过多")
        val initial = sources.map {
            val path = fs.source(it)
            fs.rejectRecursiveTarget(path, target)
            path to path.stat()
        }
        val names = Names()
        var bytes = 0L
        val inputs = initial.map { (path, attrs) ->
            val stamp = snapshot(path, attrs, task) { _, current, name ->
                names.add(name)
                if (current.isRegularFile) {
                    ensure(current.size() in 0L..(limits.bytes - bytes), "文件超过压缩容量限制")
                    bytes += current.size()
                }
            }
            Input(path, attrs, stamp)
        }
        return Plan(inputs, names.entries, bytes)
    }

    /** Passing null verifies the source again without emitting a second round of write progress. */
    private fun consume(plan: Plan, task: OpTask, zip: ZipOutputStream?): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        var seen = 0
        var bytes = 0L
        for (source in plan.inputs) {
            val current = snapshot(source.path, source.attrs, task) { path, attr, name ->
                ensure(++seen <= plan.entries, "压缩源目录新增了文件")
                validate(name)
                zip?.putNextEntry(ZipEntry(name).apply { time = attr.lastModifiedTime().toMillis() })
                if (attr.isRegularFile) {
                    ensure(attr.size() in 0L..(plan.bytes - bytes), "压缩期间文件长度已变化")
                    val count = path.openInput().use { task.pump(it, zip, name, attr.size(), digest) }
                    ensure(count == attr.size() && attr.matches(fs.check(path).stat()), "压缩期间文件已变化")
                    bytes += count
                }
                if (zip != null) {
                    zip.closeEntry()
                    task.advance(path.fileName.toString(), complete = true)
                }
            }
            ensure(current == source.stamp, "压缩源文件或目录成员已变化")
        }
        ensure(seen == plan.entries && bytes == plan.bytes, "压缩源文件不完整")
        return digest.digest()
    }

    fun pack(sources: List<File>, destination: File, name: String, task: OpTask): File {
        ensure(sources.isNotEmpty(), "请选择要压缩的文件")
        val target = fs.target(destination, if (name.endsWith(".zip", true)) name else name + ".zip")
        val parent = fs.parentOf(target)
        val selection = plan(sources, target, task)
        return fs.stage(target, task, parent = parent) { tree ->
            val staged = tree.root
            val written = tree.write(staged) { output ->
                ZipOutputStream(output.buffered()).use { zip ->
                    zip.setLevel(Deflater.BEST_SPEED)
                    consume(selection, task, zip)
                }
            }
            preflight(staged)
            ZipFile(staged.toFile()).use { ensure(it.size() == selection.entries, "ZIP 写入校验失败") }
            ensure(written.contentEquals(consume(selection, task, null)), "压缩期间源文件内容已变化")
        }
    }

    fun unpack(archive: File, destination: File, name: String, task: OpTask): File {
        val target = fs.target(destination, name)
        return fs.stage(target, task) { tree ->
            val staged = tree.root
            tree.directory(staged)
            open(archive) { zip ->
                val free = destination.usableSpace
                val allowed = if (free > 0) minOf(limits.bytes, maxOf(0, free - 8L * 1024 * 1024)) else limits.bytes
                val packed = fs.check(archive.toPath()).stat().size()
                val names = Names()
                val entries = zip.entries()
                var created = 0
                var total = 0L
                while (entries.hasMoreElements()) {
                    task.check()
                    val entry = entries.nextElement()
                    val parts = names.add(entry.name)
                    ensure(entry.size in 0L..(allowed - total), "解压超过容量上限或存储空间不足")
                    total += entry.size
                    ensure(total <= 128L * 1024 * 1024 || total / 400 <= packed, "ZIP 膨胀比例异常")
                    var parent = fs.check(staged, internal = true)
                    val levels = if (entry.isDirectory) parts.size else parts.size - 1
                    for (i in 0 until levels) {
                        val next = parent.resolve(parts[i])
                        if (!next.existsWithoutLinks()) {
                            ensure(++created <= limits.entries, "ZIP 展开后条目过多")
                            tree.directory(next)
                        }
                        ensure(fs.check(next, internal = true).stat().isDirectory, "ZIP 内文件夹名称冲突")
                        parent = next
                    }
                    if (entry.isDirectory) {
                        ensure(entry.size == 0L, "ZIP 目录数据无效")
                    } else {
                        ensure(++created <= limits.entries, "ZIP 展开后条目过多")
                        val output = parent.resolve(parts.last())
                        ensure(output.startsWith(staged), "ZIP 条目越界")
                        val crc = CRC32()
                        // Only regular files are materialized. Unix link metadata is never followed.
                        CheckedInputStream(zip.getInputStream(entry), crc).use { input ->
                            val count = tree.write(output) { task.pump(input, it, parts.last(), entry.size) }
                            ensure(count == entry.size && crc.value == entry.crc, "ZIP 数据校验失败")
                        }
                    }
                    task.advance(parts.last(), complete = true)
                }
            }
        }
    }
}
