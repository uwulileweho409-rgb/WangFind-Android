package com.wangfind.android.jobs

import com.wangfind.android.model.Entry
import com.wangfind.android.model.Op
import com.wangfind.android.storage.Boundaries
import com.wangfind.android.storage.StaleEntry
import com.wangfind.android.storage.Volume
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes

/** Snapshot before enqueue. An external list must not be able to alter a queued user selection. */
internal fun Command.freezeSelection(): Command = when (this) {
    is Command.Files -> copy(entries = entries.toList())
    else -> this
}

/**
 * Capture directory identities on the IO dispatcher, before waiting for an earlier job.
 * File identity checks in Browser and FileOps remain mandatory for every selected item.
 * Neither a path string nor a matching mount label suffices after a modal conflict.
 */
internal class MutationScope private constructor(
    private val mounts: Map<String, String>,
    private val directories: Map<File, Any>,
    private val unkeyed: Map<String, Any> = emptyMap(),
    private val selectedDirectory: File? = null
) {
    fun verify(volumes: List<Volume>) {
        if (mounts != volumes.associate { it.root to it.mediaName }) throw StaleEntry()
        for ((path, key) in directories) {
            if (key != identity(path, volumes)) throw StaleEntry()
        }
    }

    fun verifyTarget(folder: File, volumes: List<Volume>) {
        if (selectedDirectory != null) {
            if (selectedDirectory != folder) throw StaleEntry()
            // A document provider can return after a remount of the same directory path.
            verify(volumes)
            return
        }
        if (directories[folder] != identity(folder, volumes)) throw StaleEntry()
    }

    /** Check only the current item. Completed moves and explicit skips no longer belong to this job. */
    fun verifySource(entry: Entry, volumes: List<Volume>) {
        if (entry.identity.isNotBlank()) return // Browser.verified compares the original stable identity.
        val original = unkeyed[entry.path] ?: throw StaleEntry()
        if (original != sourceKey(entry, volumes)) throw StaleEntry()
    }

    companion object {
        private fun sourceKey(entry: Entry, volumes: List<Volume>): Any? {
            val file = Boundaries.checked(File(entry.path), volumes, allowRoot = false)
            val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (entry.dir != attrs.isDirectory || !entry.dir && !attrs.isRegularFile) throw StaleEntry()
            val key = attrs.fileKey() ?: return null
            // A non-null UnixFileKey can still contain a zero inode on some FUSE implementations.
            val inode = try {
                (Files.getAttribute(file.toPath(), "unix:ino", NOFOLLOW_LINKS) as? Number)?.toLong()
            } catch (_: UnsupportedOperationException) {
                android.system.Os.lstat(file.path).st_ino
            } catch (_: IllegalArgumentException) {
                android.system.Os.lstat(file.path).st_ino
            }
            return key.takeIf { inode != null && inode > 0 }
        }

        private fun identity(folder: File, volumes: List<Volume>): Any {
            val path = Boundaries.checked(folder, volumes).toPath()
            val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (!attributes.isDirectory) throw StaleEntry()
            // Android's UnixFileKey combines the device number and inode.
            return attributes.fileKey() ?: Boundaries.stat(folder)?.identity?.takeIf { it.isNotBlank() }
                ?: throw IOException("无法确认目标目录身份，请在本地可用存储上重试")
        }

        fun captureDirectory(folder: File, volumes: List<Volume>): MutationScope {
            if (volumes.isEmpty()) throw SecurityException()
            val folders = volumes.mapTo(linkedSetOf()) { it.dir }.apply { add(folder) }
            return MutationScope(
                volumes.associate { it.root to it.mediaName },
                folders.associateWith { identity(it, volumes) }, selectedDirectory = folder
            )
        }

        fun capture(command: Command, volumes: List<Volume>, selection: MutationScope? = null): MutationScope {
            if (volumes.isEmpty()) throw SecurityException()
            selection?.verify(volumes)
            val paths = volumes.mapTo(linkedSetOf()) { it.dir }
            val sourceKeys = mutableMapOf<String, Any>()
            when (command) {
                is Command.Create -> paths += command.parent
                is Command.Incoming -> paths += command.parent
                is Command.Files -> {
                    if (command.op != Op.RESTORE && command.op != Op.PURGE) {
                        for (entry in command.entries) {
                            if (entry.identity.isNotBlank()) continue
                            if (selection != null) {
                                // Do not turn paste into another chance to capture a replacement.
                                selection.unkeyed[entry.path]?.let { sourceKeys[entry.path] = it }
                                continue
                            }
                            try {
                                sourceKey(entry, volumes)?.let { sourceKeys[entry.path] = it }
                            } catch (_: IOException) {
                                // Fail on this item's turn. A later occupant must never supply the missing proof.
                            }
                        }
                    }
                    command.destination?.let { paths.add(it) }
                    if (command.op in setOf(Op.RENAME, Op.BATCH_RENAME, Op.ZIP, Op.UNZIP)) {
                        for (entry in command.entries) {
                            paths += File(entry.path).parentFile ?: throw StaleEntry()
                        }
                    }
                    if (command.op == Op.RESTORE && command.destination == null) {
                        for (entry in command.entries) {
                            paths += File(entry.evidence).parentFile ?: throw StaleEntry()
                        }
                    }
                }
            }
            return MutationScope(
                volumes.associate { it.root to it.mediaName },
                paths.associateWith { identity(it, volumes) }, sourceKeys,
                (command as? Command.Incoming)?.parent
            )
        }
    }
}
