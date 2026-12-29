package com.wangfind.android.ops

import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.Channels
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

    private data class CentralDirectory(
        val start: Long, val bytes: Long, val footer: Long, val size: Long, val count: Int
    )

    // Limit the directory before ZipFile allocates it. Use its physical end to allow a prefixed ZIP.
    private fun preflight(path: Path): CentralDirectory =
        FileChannel.open(path, READ, NOFOLLOW_LINKS).use { channel ->
            val size = channel.size()
            val length = minOf(size, 65_557L + 20).toInt() // comment, EOCD and optional ZIP64 locator
            val tail = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN)
            channel.position(size - length)
            while (tail.hasRemaining()) ensure(channel.read(tail) > 0, "ZIP 读取中断")
            fun u16(i: Int) = tail.getShort(i).toInt() and 0xffff
            for (i in length - 22 downTo 0) {
                if (tail.getInt(i) != 0x06054b50 || i + 22 + u16(i + 20) != length) continue
                requireZip(u16(i + 4) == 0 && u16(i + 6) == 0 && u16(i + 8) == u16(i + 10),
                    "暂不支持分卷 ZIP")
                val bytes = tail.getInt(i + 12).toLong() and 0xffffffffL
                val records = u16(i + 10)
                requireZip(records <= limits.entries && bytes <= 32L * 1024 * 1024, "ZIP 目录过大")
                requireZip(bytes >= records * 46L, "ZIP 目录记录不完整")
                val end = size - length + i
                val offset = tail.getInt(i + 16).toLong() and 0xffffffffL
                // The last central-directory comment can itself contain a locator signature.
                // Ordinary and prefixed ZIPs do not have a ZIP64 end record.
                if (offset + bytes != end && i >= 20 && tail.getInt(i - 20) == 0x07064b50 &&
                    tail.getInt(i - 16) == 0 && tail.getInt(i - 4) == 1) {
                    val position = tail.getLong(i - 12)
                    if (position in bytes..(end - 76)) {
                        val header = ByteBuffer.allocate(56).order(ByteOrder.LITTLE_ENDIAN)
                        channel.position(position)
                        while (header.hasRemaining()) ensure(channel.read(header) > 0, "ZIP 读取中断")
                        if (header.getInt(0) == 0x06064b50 && header.getLong(4) == end - 32 - position) {
                            requireZip(header.getInt(16) == 0 && header.getInt(20) == 0 &&
                                header.getLong(24) == records.toLong() && header.getLong(32) == records.toLong() &&
                                header.getLong(40) == bytes, "ZIP64 目录不一致")
                            return@use CentralDirectory(position - bytes, bytes, end - 20, size, records)
                        }
                    }
                }
                requireZip(end >= bytes, "ZIP 目录位置无效")
                return@use CentralDirectory(end - bytes, bytes, end, size, records)
            }
            throw ArchiveRuleException("ZIP 文件不完整")
        }

    // Metadata and paths alone cannot distinguish an in-place edit restored to its old time.
    // Read the bounded directory (names, sizes, CRCs) from disk, without reusing ZipFile's cache.
    private fun directoryStamp(path: Path, before: BasicFileAttributes, task: OpTask): ByteArray {
        val changed = "压缩包在解压期间发生变化，请重新选择"
        ensure(before.matches(fs.check(path).stat()), changed)
        val central = preflight(path)
        val trailer = central.size - central.footer
        ensure(central.size == before.size() && trailer in 22L..65_577L, changed)
        val digest = MessageDigest.getInstance("SHA-256")
        FileChannel.open(fs.check(path), READ, NOFOLLOW_LINKS).use { file ->
            ensure(file.size() == central.size, changed)
            val buffer = ByteBuffer.allocate(64 * 1024)
            fun read(start: Long, length: Long) {
                file.position(start)
                var remaining = length
                while (remaining > 0) {
                    task.check()
                    buffer.clear()
                    buffer.limit(minOf(buffer.capacity().toLong(), remaining).toInt())
                    val n = file.read(buffer)
                    ensure(n > 0, changed)
                    digest.update(buffer.array(), 0, n)
                    remaining -= n
                }
            }
            read(central.start, central.bytes)
            if (central.start + central.bytes != central.footer) read(central.start + central.bytes, 56)
            read(central.footer, trailer)
            ensure(file.size() == central.size, changed)
        }
        ensure(before.matches(fs.check(path).stat()), changed)
        return digest.digest()
    }

    /**
     * ZipFile can share an old directory with a reader still holding the same file key
     * and time. Compare each entry against the current on-disk record in order. Comparing
     * just a set of names would miss two entries that exchanged names. Keep memory
     * independent of the number of items. ZipFile still handles decompression and ZIP64 sizes.
     */
    private class CurrentEntries(private val input: DataInputStream, central: CentralDirectory) {
        private val head = ByteBuffer.allocate(46).order(ByteOrder.LITTLE_ENDIAN)
        private val scratch = ByteArray(4096)
        private var remaining = central.bytes
        private fun u16(at: Int) = head.getShort(at).toInt() and 0xffff
        private fun u32(at: Int) = head.getInt(at).toLong() and 0xffffffffL

        fun confirm(entry: ZipEntry) {
            val changed = "压缩包目录已更新，请关闭旧预览后重试"
            requireZip(remaining >= head.capacity(), changed)
            input.readFully(head.array())
            val length = u16(28)
            val extra = u16(30) + u16(32)
            remaining -= head.capacity() + length + extra
            requireZip(remaining >= 0 && length in 1..scratch.size && head.getInt(0) == 0x02014b50 &&
                u16(10) == entry.method && u32(16) == entry.crc &&
                (u32(20) == entry.compressedSize || u32(20) == 0xffffffffL) &&
                (u32(24) == entry.size || u32(24) == 0xffffffffL), changed)
            input.readFully(scratch, 0, length)
            val name = entry.name.toByteArray(Charsets.UTF_8)
            requireZip(name.size == length && name.indices.all { name[it] == scratch[it] }, changed)
            var left = extra
            while (left > 0) {
                val n = minOf(left, scratch.size)
                input.readFully(scratch, 0, n)
                left -= n
            }
        }
    }

    private fun <T> open(archive: File, body: (ZipFile, CurrentEntries) -> T): T {
        val path = fs.source(archive)
        val before = path.stat()
        ensure(before.isRegularFile, "请选择 ZIP 文件")
        val central = preflight(path)
        val result = ZipFile(fs.check(path).toFile()).use { zip ->
            ensure(zip.size() <= limits.entries, "ZIP 条目过多")
            FileChannel.open(fs.check(path), READ, NOFOLLOW_LINKS).use { channel ->
                requireZip(central.size == before.size() && channel.size() == central.size &&
                    zip.size() == central.count, "压缩包目录已变化，请重新选择")
                channel.position(central.start)
                DataInputStream(Channels.newInputStream(channel).buffered(64 * 1024)).use {
                    body(zip, CurrentEntries(it, central))
                }
            }
        }
        requireZip(before.matches(fs.check(path).stat()), "压缩包在读取期间发生变化，请重新选择")
        return result
    }

    fun list(archive: File, limit: Int, task: OpTask): List<ArchiveItem> = open(archive) { zip, current ->
        val items = mutableListOf<ArchiveItem>()
        val entries = zip.entries()
        val names = Names()
        var total = 0L
        // Even a one-row preview must detect a conflicting or unsafe entry at the end.
        while (entries.hasMoreElements()) {
            task.check()
            val entry = entries.nextElement()
            current.confirm(entry)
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
            path to fs.groupAttributes(path)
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
            if (attrs.isDirectory) fs.sourceTreeCheck?.invoke(path.toString(), stamp)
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
        val parent = fs.parentOf(target)
        val input = fs.source(archive)
        val original = input.stat()
        ensure(original.isRegularFile, "请选择 ZIP 文件")
        val stamp = directoryStamp(input, original, task)
        return fs.stage(target, task, parent = parent, verifyInput = {
            ensure(stamp.contentEquals(directoryStamp(input, original, task)),
                "压缩包内容已更新，请重新解压")
        }, beforePublish = {
            ensure(original.matches(fs.check(input).stat()), "压缩包在解压期间发生变化，请重新选择")
        }) { tree ->
            val staged = tree.root
            tree.directory(staged)
            open(archive) { zip, current ->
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
                    current.confirm(entry)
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
