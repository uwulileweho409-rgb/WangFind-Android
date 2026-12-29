package com.wangfind.android.ops

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.DirectoryIteratorException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.DELETE_ON_CLOSE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

data class TrashEntry(
    val id: String,
    val original: File,
    val trashedAt: Long,
    val directory: Boolean,
    val size: Long,
    val metadataMissing: Boolean = false,
    // A trusted private receipt may still give the correct original path after the
    // shared one disappears. Only a matching pair can offer permanent removal.
    val receiptPairIntact: Boolean = false,
    // Live metadata for this selection only. Never read from or written to a receipt.
    val payloadBinding: String? = null
)

/**
 * Bounded metadata snapshot of the entire selection, including empty directories.
 * Unstable identifiers or a reordered traversal after a remount fail closed at purge.
 * A folder time can change when an unrelated temporary item is added and removed,
 * so use each surviving child's own identity and each ordinary file's precise mtime.
 */
internal class TreeInventory(private val base: Path) {
    private val digest = MessageDigest.getInstance("SHA-256")
    private var stable = true
    var bytes: Long = 0
        private set

    private fun field(text: String) {
        digest.update(text.toByteArray())
        digest.update(0.toByte())
    }

    fun add(path: Path, attrs: BasicFileAttributes) {
        val key = attrs.fileKey()?.toString()
        if (key.isNullOrEmpty()) stable = false
        field(base.relativize(path).toString())
        field(key.orEmpty())
        if (attrs.isDirectory) {
            field("D")
        } else {
            field("F")
            field(attrs.size().toString())
            field(attrs.lastModifiedTime().toString())
            bytes = Math.addExact(bytes, attrs.size())
        }
    }

    // For the short interval across a blocking grant query only. The persistent
    // receipt format must continue to tolerate unrelated directory time changes.
    fun addDirectoryState(path: Path, attrs: BasicFileAttributes) {
        ensure(attrs.isDirectory, "子目录已被替换，请重新选择")
        add(path, attrs)
        field(attrs.size().toString())
        field(attrs.lastModifiedTime().toString())
    }

    fun finish(requireStable: Boolean = false): String {
        ensure(!requireStable || stable, "无法确认目录中的文件身份，已保留原文件")
        val value = Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest())
        return if (stable) value else "-" + value
    }
}

/** A final metadata-only pass catches late arrivals while earlier children were being hashed. */
internal fun SafeFiles.treeMetadata(
    base: Path, task: OpTask, internal: Boolean = false, requireStable: Boolean = true,
    onDirectory: ((Path, BasicFileAttributes) -> Unit)? = null
): String {
    task.check()
    val current = TreeInventory(check(base, internal))
    task.walk(base) { path, attrs ->
        current.add(path, attrs)
        if (attrs.isDirectory && path != base) onDirectory?.invoke(path, attrs)
    }
    return current.finish(requireStable)
}

/**
 * One digest per tree, plus just the subdirectory names in parent-first order.
 * Both sides of a move share the memory budget. Overflow uses the same private,
 * delete-on-close storage as OwnedTree. No public path is used for scratch space.
 */
internal class DirectoryChecks(private val fs: SafeFiles, private val bufferLimit: Int = 1024 * 1024) : Closeable {
    private data class Tree(val base: Path, val internal: Boolean, val count: Long, val stamp: String)
    private val trees = mutableListOf<Tree>()
    private val memory = object : ByteArrayOutputStream() {
        fun input() = ByteArrayInputStream(buf, 0, count)
    }
    private var output = DataOutputStream(memory)
    private var journal: FileChannel? = null

    private fun remember(name: String) {
        if (journal == null && memory.size() + 2 + name.length * 3 > bufferLimit) {
            val dir = Files.createDirectories(fs.receipts)
            ensure(dir.stat().isDirectory, "无法使用应用校验目录")
            val channel = FileChannel.open(dir.resolve("operation-" + UUID.randomUUID()),
                READ, WRITE, CREATE_NEW, DELETE_ON_CLOSE)
            journal = channel
            output = DataOutputStream(BufferedOutputStream(Channels.newOutputStream(channel)))
            memory.writeTo(output)
        }
        output.writeUTF(name)
    }

    fun metadata(base: Path, task: OpTask, internal: Boolean = false, requireStable: Boolean = true): String {
        val proof = TreeInventory(base)
        var count = 0L
        val result = fs.treeMetadata(base, task, internal, requireStable) { path, attrs ->
            remember(base.relativize(path).toString())
            proof.addDirectoryState(path, attrs)
            count++
        }
        if (count != 0L) trees.add(Tree(base, internal, count, proof.finish()))
        return result
    }

    fun verify(task: OpTask) {
        if (trees.isEmpty()) return
        task.check()
        output.flush()
        val reader = DataInputStream(journal?.let {
            BufferedInputStream(Channels.newInputStream(it.position(0L)))
        } ?: memory.input())
        for (tree in trees) {
            val base = fs.check(tree.base, tree.internal)
            ensure(base.stat().isDirectory, "目录已被替换，请重新选择")
            val current = TreeInventory(base)
            var remaining = tree.count
            while (remaining-- > 0) {
                task.check()
                val child = base.resolve(reader.readUTF())
                ensure(child != base && child.startsWith(base) && child == child.normalize(), "目录校验记录异常")
                // NOFOLLOW on each parent before any descendant. No readdir or file reads.
                current.addDirectoryState(child, child.stat())
            }
            ensure(current.finish() == tree.stamp, "子目录已变化，已停止操作")
        }
        task.check()
    }

    override fun close() {
        journal?.close()
    }
}

/**
 * Each volume is self contained. The private receipt takes precedence over untrusted shared
 * storage, but losing app data never strands the payload. Metadata is relative to the volume.
 */
internal class TrashBox(private val fs: SafeFiles) {
    private val ids = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
    private data class Proof(val keys: String, val bytes: ByteArray)
    private data class Receipt(val item: TrashEntry, val stamp: String?, val proof: Proof?)
    private data class Record(
        val slot: Path, val item: TrashEntry, val binding: String, val stamp: String?, val proof: Proof?,
        val payload: BasicFileAttributes
    ) {
        val data: Path get() = slot.resolve("data")
    }

    // This is a local change detector, not a source of authority to access any path.
    // FAT/FUSE remounts may change identifiers. Such entries remain recoverable.
    private fun tag(attrs: BasicFileAttributes): String {
        val stamp = if (attrs.isDirectory) "D" else "F:" + attrs.size() + ":" + attrs.lastModifiedTime()
        val key = attrs.fileKey()?.toString().orEmpty() + ":" + stamp
        return Base64.getUrlEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(key.toByteArray()))
    }

    private fun receipt(id: String) = fs.receipts.resolve(id + ".txt")
    private fun meta(slot: Path) = slot.resolve("origin.txt")

    // A mount path can be reused after a removable volume goes away. Include the identities
    // of its root, the bin and the UUID slot. A missing key never authorizes any deletion.
    private fun digest(vararg keys: Any?): String {
        val fields = keys.map { it?.toString().orEmpty() }
        val bytes = MessageDigest.getInstance("SHA-256").digest(fields.joinToString("\u0000").toByteArray())
        val text = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        return if (fields.any { it.isBlank() }) "-" + text else text
    }

    private fun binding(slot: Path): String {
        val root = fs.root(slot)
        val attrs = fs.check(slot, internal = true).stat()
        ensure(attrs.isDirectory, "回收目录已变化")
        return digest(root, root.stat().fileKey(), slot.parent.stat().fileKey(), attrs.fileKey())
    }

    // Bind even an unverified legacy row to the slot and the object actually listed.
    // The original path, recorded size and receipt status cannot identify that object.
    private fun payloadBinding(anchor: String, attrs: BasicFileAttributes) =
        digest(anchor, attrs.fileKey(), attrs.isDirectory, attrs.size(), attrs.lastModifiedTime())

    private fun metadataKeys(slot: Path): String = digest(
        fs.receipts.stat().fileKey(), receipt(slot.fileName.toString()).stat().fileKey(), meta(slot).stat().fileKey()
    )

    private fun requireBinding(record: Record) {
        ensure(binding(record.slot) == record.binding, "存储设备或回收目录已变化，请重新核对")
    }

    private fun metadataBytes(file: Path): ByteArray {
        val attr = file.stat()
        ensure(attr.isRegularFile && attr.size() in 1L..MAX_METADATA.toLong(), "恢复记录无效")
        val bytes = ByteArray(attr.size().toInt())
        DataInputStream(file.openInput()).use {
            it.readFully(bytes)
            ensure(it.read() == -1 && attr.matches(file.stat()), "恢复记录已变化")
        }
        return bytes
    }

    private fun requireMetadata(record: Record, proof: Proof) {
        requireBinding(record)
        ensure(metadataBytes(receipt(record.item.id)).contentEquals(proof.bytes) &&
            metadataBytes(meta(record.slot)).contentEquals(proof.bytes) &&
            metadataKeys(record.slot) == proof.keys, "恢复记录已被替换")
    }

    private data class Snapshot(val bytes: Long, val metadata: String, val stamp: String)

    /**
     * V5 binds every regular file's contents to the ordered metadata. Keep only two
     * incremental hashes in memory. For multi-node removal, journal each digest
     * for a second comparison immediately before deleting its own path.
     */
    private fun snapshot(
        base: Path, task: OpTask, internal: Boolean = false, selected: OwnedTree? = null
    ): Snapshot {
        val inventory = TreeInventory(base)
        val contents = MessageDigest.getInstance("SHA-256")
        task.walk(base) { node, attrs ->
            inventory.add(node, attrs)
            val hash = if (attrs.isRegularFile) {
                ensure(attrs.matches(fs.check(node, internal).stat()), "文件已变化，请重新核对")
                task.hash(node).also {
                    ensure(attrs.matches(fs.check(node, internal).stat()), "计算校验值时文件已变化")
                    contents.update(it)
                }
            } else null
            selected?.record(node, attrs, hash)
        }
        val metadata = inventory.finish()
        contents.update(metadata.toByteArray())
        val stamp = Base64.getUrlEncoder().withoutPadding().encodeToString(contents.digest())
        return Snapshot(inventory.bytes, metadata, if (metadata.length == DIGEST_LENGTH) stamp else "-" + stamp)
    }

    fun put(
        path: Path, task: OpTask, expected: String? = null,
        verifyPublishedTree: (DirectoryChecks) -> Unit = {}, verifyDestination: () -> Unit = {},
        verifyCopy: () -> Unit = {}
    ): TrashEntry {
        val origin = fs.parentOf(path)
        val root = fs.root(path)
        val rootKey = root.stat().fileKey()
        val before = path.stat()
        val captured = snapshot(path, task)
        val (size, metadata, stamp) = captured
        if (before.isDirectory) fs.sourceTreeCheck?.invoke(path.toString(), metadata)
        ensure(expected == null || expected == metadata, "源文件已变化，已保留原文件")
        val id = UUID.randomUUID().toString()
        val entry = TrashEntry(id, path.toFile(), System.currentTimeMillis(), before.isDirectory, size)
        val relative = root.relativize(path)
        relative.forEach { safeName(it.toString()) }
        val header = listOf(
            "WangFind/5", id, entry.trashedAt.toString(), if (entry.directory) "D" else "F",
            size.toString(), relative.toString(), tag(before), stamp
        )
        val bin = root.resolve(TRASH)
        ensure(fs.check(root).stat().fileKey() == rootKey, "存储设备已变化")
        if (!bin.existsWithoutLinks()) Files.createDirectory(bin)
        ensure(fs.check(bin, internal = true).stat().isDirectory, "回收站目录不可用")
        val slot = Files.createDirectory(bin.resolve(id))
        val data = slot.resolve("data")
        val anchor = binding(slot)
        var prepared: Record? = null
        try {
            Files.createDirectories(fs.receipts)
            ensure(fs.receipts.stat().isDirectory, "应用恢复目录不可用")
            val proof = receipt(id).writeNew { local ->
                meta(slot).writeNew { shared ->
                    val keys = metadataKeys(slot)
                    val bytes = (header + anchor + keys).joinToString("\n").toByteArray()
                    ensure(bytes.size <= MAX_METADATA, "原始路径太长，无法保存恢复信息")
                    local.write(bytes)
                    shared.write(bytes)
                    Proof(keys, bytes)
                }
            }
            val item = entry.copy(payloadBinding = payloadBinding(anchor, before))
            val record = Record(slot, item, anchor, stamp, proof, before)
            prepared = record
            task.commitCheck()
            val lateStamp = if (before.isRegularFile) optionalChangeTime(path) else null
            // Nested edits need not change the top directory. Never move an unverified
            // late arrival into a slot whose receipt describes a different selection.
            ensure(snapshot(path, task) == captured, "源文件已变化，已保留原文件")
            // For a cross-volume move, re-read the published destination last.
            verifyCopy()
            // Compare each tree once after the potentially blocking grant query.
            // Check the live grant again after a long walk, even without AppOps events.
            val directories = if (before.isDirectory) DirectoryChecks(fs) else null
            directories.use {
                if (it != null) {
                    task.commitCheck()
                    ensure(it.metadata(path, task) == metadata, "源目录已变化，已保留原文件")
                    verifyPublishedTree(it)
                }
                task.commitCheck()
                it?.verify(task)
            }
            // Directory checks can outlive the receipt or a published copy.
            // Verify these small, fixed bindings at the actual move boundary.
            requireMetadata(record, proof)
            verifyDestination()
            task.check()
            fs.requireParent(path, origin)
            ensure(before.matches(fs.check(path).stat()), "文件已变化，请刷新后重试")
            data.requireAbsent()
            if (lateStamp != null) ensure(lateStamp == preciseUnixChangeTime(
                fs.check(path), singleLink = false), "源文件已变化，已保留原文件")
            task.check()
            // The UUID owns a fresh directory on the same volume. Never let an EXDEV
            // fallback copy then delete a source, even on a nested mount.
            Files.move(path, data, ATOMIC_MOVE)
            return item.copy(metadataMissing = anchor.length != DIGEST_LENGTH ||
                stamp.length != DIGEST_LENGTH || proof.keys.length != DIGEST_LENGTH,
                receiptPairIntact = anchor.length == DIGEST_LENGTH && proof.keys.length == DIGEST_LENGTH)
        } catch (e: Exception) {
            prepared?.let(::removeMetadata)
            throw e
        }
    }

    private fun parse(
        file: Path, root: Path, id: String, payload: BasicFileAttributes, anchor: String, trusted: Boolean
    ): Receipt? = try {
        val directory = payload.isDirectory
        val bytes = metadataBytes(file)
        val fields = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
            .split('\n', limit = 11)
        val legacy = fields.size == 6 && fields[0] == "WangFind/1" ||
            fields.size == 7 && fields[0] == "WangFind/2" ||
            fields.size == 8 && fields[0] == "WangFind/3" ||
            fields.size == 10 && fields[0] == "WangFind/4"
        val current = fields.size == 10 && fields[0] == "WangFind/5"
        ensure(!trusted || !current || fields[8] == anchor, "存储设备已变化")
        ensure((legacy || current) && fields[1] == id &&
            fields[3] == (if (directory) "D" else "F"), "恢复记录不匹配")
        val time = fields[2].toLong()
        val size = fields[4].toLong()
        ensure(time > 0 && size >= 0, "恢复记录无效")
        var path = root
        for (name in fields[5].split('/')) path = path.resolve(safeName(name))
        ensure(fs.root(path) == root && path != root, "原路径已无效")
        fs.requireMutable(path)
        val bound = current && trusted && anchor.length == DIGEST_LENGTH && fields[8] == anchor
        val stamp = fields.getOrNull(7)?.takeIf { bound && it.length == DIGEST_LENGTH }
        val proof = fields.getOrNull(9)?.takeIf { bound && it.length == DIGEST_LENGTH }?.let { Proof(it, bytes) }
        val changed = stamp == null || proof == null || fields[6] != tag(payload) ||
            !directory && size != payload.size()
        Receipt(TrashEntry(id, path.toFile(), time, directory, size, metadataMissing = changed), stamp, proof)
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun read(root: Path, slot: Path): Record {
        val id = slot.fileName.toString()
        val anchor = binding(slot)
        val attr = fs.check(slot.resolve("data"), internal = true).stat()
        val trusted = try {
            parse(receipt(id), root, id, attr, anchor, trusted = true)
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
        val origin = trusted?.item
            ?: parse(meta(slot), root, id, attr, anchor, trusted = false)?.item
            ?: TrashEntry(id, root.resolve("恢复文件_" + id.take(8)).toFile(),
                slot.stat().lastModifiedTime().toMillis(), attr.isDirectory,
                if (attr.isRegularFile) attr.size() else 0, metadataMissing = true)
        val item = origin.copy(payloadBinding = payloadBinding(anchor, attr))
        val record = Record(slot, item, anchor, trusted?.stamp, trusted?.proof, attr)
        val proof = record.proof ?: return record
        return try {
            requireMetadata(record, proof)
            record.copy(item = item.copy(receiptPairIntact = true))
        } catch (_: IOException) {
            // A missing, edited or swapped shared receipt cannot revoke recovery.
            record
        } catch (_: SecurityException) {
            record
        }
    }

    fun list(task: OpTask): List<TrashEntry> {
        val results = mutableListOf<TrashEntry>()
        for (root in fs.roots) {
            task.check()
            val bin = root.resolve(TRASH)
            try {
                fs.check(bin, internal = true)
                Files.newDirectoryStream(bin).use { slots ->
                    for (slot in slots) {
                        task.check()
                        if (!ids.matches(slot.fileName.toString())) continue
                        try {
                            results += read(root, slot).item
                        } catch (_: IOException) {
                            // Incomplete preparation or unsafe entry. Never erase it automatically.
                        }
                    }
                }
            } catch (_: IOException) {
                // No trash yet, or this particular volume is not currently accessible.
            } catch (_: SecurityException) {
                // A revoked volume must not hide results from other granted volumes.
            } catch (_: DirectoryIteratorException) {
                // A removable drive disappeared while listing it.
            }
        }
        return results.sortedByDescending { it.trashedAt }
    }

    private fun find(id: String): Record {
        ensure(ids.matches(id), "无效的回收记录")
        val records = fs.roots.mapNotNull { root ->
            try {
                val bin = fs.check(root.resolve(TRASH), internal = true)
                val slot = bin.resolve(id)
                val present = try {
                    slot.existsWithoutLinks()
                } catch (failure: FileSystemException) {
                    // A different volume can have a regular file named like the bin.
                    // Only this confirmed ENOTDIR case proves there can be no slot.
                    if (!bin.stat().isRegularFile) throw failure
                    false
                }
                if (present) read(root, slot) else null
            } catch (_: java.nio.file.NoSuchFileException) {
                null
            }
        }
        return records.singleOrNull() ?: throw IOException("未找到唯一的回收记录，请刷新")
    }

    fun restoreMetadata(id: String, payload: String?, task: OpTask): String {
        val record = find(id)
        ensure(record.payload.isDirectory && payload != null && payload == record.item.payloadBinding,
            "回收文件夹已变化，请重新选择")
        return fs.treeMetadata(record.data, task, internal = true, requireStable = false)
    }

    fun restore(
        id: String, name: String?, directory: File?, task: OpTask, onCommitted: (File) -> Unit = {},
        checkSelection: (TrashEntry) -> Unit = {}, checkDirectory: ((String) -> Unit)? = null
    ): File {
        val record = find(id)
        checkSelection(record.item)
        val original = record.item.original
        val folder = directory ?: original.parentFile ?: throw IOException("请指定还原文件夹")
        val target = try {
            fs.target(folder, name ?: original.name)
        } catch (occupied: FileAlreadyExistsException) {
            // A deep replacement need not change the top directory. Only the
            // conflicting folder needs a metadata walk before the prompt.
            if (record.payload.isDirectory && checkDirectory != null) {
                checkDirectory(fs.treeMetadata(record.data, task, internal = true, requireStable = false))
            }
            throw occupied
        }
        ensure(fs.root(target) == fs.root(record.slot), "请还原到同一存储设备")
        val parent = fs.parentOf(target)
        // Keep the exact attributes used by read() for checkSelection through publication.
        // A swap during the callback or target checks must fail before hashing the replacement.
        val before = record.payload
        ensure(before.matches(fs.check(record.data, internal = true).stat()),
            "回收文件已变化，请重新选择")
        // An edited or legacy payload can be recovered. Bind the current tree instead
        // of requiring the old purge stamp, then check for changes during this restore.
        val selected = snapshot(record.data, task, internal = true)
        // Reuse this inventory after a prompt. It also covers a late name
        // conflict first detected during publish, without a separate walk.
        if (before.isDirectory) checkDirectory?.invoke(selected.metadata)
        task.commitCheck()
        val lateStamp = if (before.isRegularFile) optionalChangeTime(record.data) else null
        ensure(snapshot(record.data, task, internal = true) == selected,
            "回收文件在还原过程中已变化，请刷新后重试")
        // A configured root can include several devices. A plain cross-device move may
        // copy directly into a visible name and delete the only recoverable payload.
        ensure(fs.sameVolume(record.data, parent.directory),
            "无法确认还原位置与回收站在同一设备，已保留回收内容")
        val directories = if (before.isDirectory) DirectoryChecks(fs) else null
        directories.use {
            if (it != null) {
                task.commitCheck()
                // Retain recovery of legacy entries without requiring an old purge stamp.
                ensure(it.metadata(record.data, task, internal = true, requireStable = false) == selected.metadata,
                    "回收文件夹在还原过程中已变化，请刷新后重试")
            }
            task.commitCheck()
            it?.verify(task)
        }
        requireBinding(record)
        if (lateStamp != null) ensure(lateStamp == preciseUnixChangeTime(
            fs.check(record.data, internal = true), singleLink = false),
            "回收文件在还原过程中已变化，请刷新后重试")
        task.check()
        fs.publish(record.data, target, before, parent)
        onCommitted(target.toFile())
        removeMetadata(record)
        fs.announce(target, before)
        return target.toFile()
    }

    private fun purgeProof(record: Record): Proof {
        val proof = record.proof ?: throw IOException("无法确认恢复记录，请先恢复并核对文件")
        ensure(record.item.receiptPairIntact && !record.item.metadataMissing && record.stamp != null,
            "无法确认原始信息，请先恢复并核对文件")
        return proof
    }

    private fun verifyForPurge(record: Record, task: OpTask, selected: OwnedTree?): Proof {
        val proof = purgeProof(record)
        val before = record.data.stat()
        val inventory = snapshot(record.data, task, internal = true, selected = selected)
        ensure(inventory.bytes == record.item.size && inventory.stamp == record.stamp &&
            before.matches(fs.check(record.data, internal = true).stat()),
            "回收文件已变化，请先恢复并核对文件")
        requireMetadata(record, proof)
        return proof
    }

    /** Read-only preflight. A later purge must take a fresh snapshot, never reuse this one. */
    fun preflightPurge(id: String, task: OpTask): TrashEntry {
        val record = find(id)
        verifyForPurge(record, task, null)
        return record.item
    }

    // An additional change detector for edits to already-read bytes during a large
    // digest. Unsupported stores retain the two-pass path. Real I/O errors abort.
    private fun changeTime(path: Path): FileTime? = preciseUnixChangeTime(path)

    /**
     * A V5 receipt for a regular file commits to exactly one full content hash
     * and its identity inventory. Verify it at the unlink boundary itself: no
     * child can be removed between checking this stamp and checking the file.
     * Never reuse a batch preflight, and never authorize a purge by metadata alone.
     */
    private fun purgeFile(
        record: Record, task: OpTask, readChangeTime: (Path) -> FileTime?, onCommitted: () -> Unit
    ): Boolean {
        val data = record.data
        ensure(record.slot == fs.root(data).resolve(TRASH).resolve(record.item.id), "拒绝删除此路径")
        val before = fs.check(data, internal = true).stat()
        ensure(before.isRegularFile && !before.fileKey()?.toString().isNullOrEmpty(), "无法确认文件身份")
        val changedAt = readChangeTime(data) ?: return false
        task.check()
        requireMetadata(record, purgeProof(record))
        task.check()
        ensure(before.matches(fs.check(data, internal = true).stat()), "回收文件已变化")
        // Computes the V5 stamp from bytes and metadata, then revalidates both
        // receipt files and the volume/bin/slot binding after the blocking read.
        val proof = verifyForPurge(record, task, null)
        task.check()
        ensure(changedAt == readChangeTime(fs.check(data, internal = true)),
            "回收文件已变化，请先恢复并核对文件")
        // The last receipt verification can itself block while another writer edits
        // already-hashed bytes and restores mtime. Recheck change time afterwards.
        task.commitCheck()
        requireMetadata(record, proof)
        task.check()
        ensure(before.matches(fs.check(data, internal = true).stat()), "回收文件已变化")
        ensure(changedAt == readChangeTime(fs.check(data, internal = true)),
            "回收文件已变化，请先恢复并核对文件")
        task.check()
        ensure(before.matches(fs.check(data, internal = true).stat()), "回收文件已变化")
        Files.delete(data)
        onCommitted()
        task.advance(data.fileName.toString(), complete = true)
        return true
    }

    /** Only called after explicit permanent deletion confirmation by the user. */
    fun purge(id: String, task: OpTask, readChangeTime: (Path) -> FileTime? = ::changeTime) =
        purge(id, task, readChangeTime, {})

    fun purge(id: String, task: OpTask, readChangeTime: (Path) -> FileTime?, onCommitted: () -> Unit) =
        purgeConfirmed(id, task, readChangeTime, {}, onCommitted)

    fun purgeConfirmed(
        id: String, task: OpTask, readChangeTime: (Path) -> FileTime?,
        checkSelection: (TrashEntry) -> Unit, onCommitted: () -> Unit
    ) {
        val record = find(id)
        checkSelection(record.item)
        if (record.item.directory || !purgeFile(record, task, readChangeTime, onCommitted)) {
            OwnedTree(fs, record.data).use { selected ->
                val proof = verifyForPurge(record, task, selected)
                // A child may be edited while another child is being checked.
                selected.erase(task, onRootDeleted = onCommitted) { requireMetadata(record, proof) }
            }
        }
        removeMetadata(record)
    }

    private fun removeMetadata(record: Record) {
        val proof = record.proof ?: return
        if (record.binding.length != DIGEST_LENGTH || proof.keys.length != DIGEST_LENGTH) return
        try {
            val local = receipt(record.item.id)
            val before = local.stat()
            if (record.data.existsWithoutLinks()) return
            // Only the exact pair of metadata files created together by put can be removed.
            // Legacy, damaged and externally replaced metadata stays in place for inspection.
            requireMetadata(record, proof)
            Files.delete(meta(record.slot))
            requireBinding(record)
            Files.delete(record.slot)
            if (before.fileKey() != null && before.matches(local.stat()) &&
                metadataBytes(local).contentEquals(proof.bytes)) Files.delete(local)
        } catch (_: IOException) {
            // Stale metadata has no payload and is ignored during listing.
        } catch (_: SecurityException) {
            // Finalized payload movement must not be reported as a failed operation.
        }
    }

    private companion object {
        const val DIGEST_LENGTH = 43 // Base64url for 32 bytes, without padding.
        const val MAX_METADATA = 16 * 1024
    }
}
