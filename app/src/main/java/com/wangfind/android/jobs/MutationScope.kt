package com.wangfind.android.jobs

import com.wangfind.android.model.DirectoryTarget
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Op
import com.wangfind.android.model.ReadKey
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

/** An authorized volume root is not necessarily the folder picked for a write. */
internal val Command.outputFolder: File?
    get() = when (this) {
        is Command.Files -> destination
        is Command.Create -> parent
        is Command.Incoming -> parent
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
    // One queue writer. A command uses either receipt IDs (restore) or absolute
    // source paths. Both survive a skip and a manual retry of the unfinished suffix.
    private val trees = mutableMapOf<String, String>()

    fun verifySourceTree(path: String, metadata: String) {
        if (trees.getOrPut(path) { metadata } != metadata)
            throw StaleEntry("文件夹内容已变化或仍在写入，请重新选择")
    }

    fun rememberTree(key: String, read: () -> String) {
        trees.getOrPut(key, read)
    }

    fun verifyRestoreTree(id: String, current: String) {
        if (trees.getOrPut(id) { current } != current)
            throw StaleEntry("回收文件夹内容已变化，请重新选择")
    }

    fun mayRetry(op: Op, remaining: List<Entry>): Boolean = remaining.all {
        val known = if (op == Op.RESTORE) it.trashPayload != null else it.identity.isNotBlank() || it.path in unkeyed
        known && (!it.dir || it.path in trees)
    }

    fun verify(volumes: List<Volume>, expected: File? = selectedDirectory) {
        if (expected != selectedDirectory) throw StaleEntry("目标文件夹已变化，请重新选择")
        if (mounts != volumes.associate { it.root to it.mediaName }) throw StaleEntry()
        for ((path, key) in directories) {
            if (key != identity(path, volumes, key)) throw StaleEntry()
        }
    }

    fun verifyTarget(folder: File, volumes: List<Volume>) {
        if (selectedDirectory != null) {
            if (selectedDirectory != folder) throw StaleEntry()
            // A document provider can return after a remount of the same directory path.
            verify(volumes)
            return
        }
        // A batch of restores may involve hundreds of other parents. Only
        // verify the selected destination and the identity of its live volume.
        val mounted = volumes.singleOrNull { Boundaries.within(folder.path, it.root) } ?: throw StaleEntry()
        if (mounts[mounted.root] != mounted.mediaName) throw StaleEntry()
        val key = directories[folder] ?: throw StaleEntry()
        if (key != identity(folder, volumes, key)) throw StaleEntry()
    }

    /** Check only the current item. Completed moves and explicit skips no longer belong to this job. */
    fun verifySource(entry: Entry, volumes: List<Volume>) {
        if (entry.identity.isNotBlank()) return // Browser.verified compares the original stable identity.
        val original = unkeyed[entry.path]
        val current = sourceKey(entry, volumes)
        if (original == null || current != original) throw StaleEntry("无法确认原文件身份，文件可能已被替换")
    }

    companion object {
        /** A file with multiple hard links has no unique index identity. Bind its
         * physical key while displaying it, not when a later paste first runs. */
        fun bindReadKeys(rows: List<Entry>, volumes: List<Volume>, search: String? = null): List<Entry> {
            if (rows.none { it.identity.isBlank() && !it.pending && it.readKey == null }) return rows
            return rows.map { entry ->
                if (entry.identity.isNotBlank() || entry.pending || entry.readKey != null) entry
                else try {
                    sourceKey(entry, volumes)?.let { entry.copy(readKey = ReadKey(it, search)) } ?: entry
                } catch (_: IOException) {
                    entry
                } catch (_: SecurityException) {
                    entry
                } catch (_: android.system.ErrnoException) {
                    entry
                }
            }
        }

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

        private fun identity(folder: File, volumes: List<Volume>, expected: Any? = null): Any {
            val path = Boundaries.checked(folder, volumes).toPath()
            if (expected is DirectoryTarget) {
                val volume = volumes.singleOrNull { Boundaries.within(folder.path, it.root) } ?: throw StaleEntry()
                val facts = Boundaries.stat(folder) ?: throw StaleEntry()
                return Boundaries.directoryTarget(folder, volume, facts) ?: throw StaleEntry()
            }
            val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (!attributes.isDirectory) throw StaleEntry()
            // Android's UnixFileKey combines the device number and inode.
            return attributes.fileKey() ?: Boundaries.stat(folder)?.identity?.takeIf { it.isNotBlank() }
                ?: throw IOException("无法确认目标目录身份，请在本地可用存储上重试")
        }

        // A queued write may verify the displayed folder, but never adopt a new occupant
        // of the same path. Retain this key through picker results, conflicts and retries.
        private fun directoryKeys(
            paths: Set<File>, volumes: List<Volume>, displayed: DirectoryTarget?
        ): Map<File, Any> = paths.associateWith { folder ->
            val expected = displayed?.takeIf { it.path == folder.path }
            val actual = identity(folder, volumes, expected)
            if (expected != null && expected != actual) throw StaleEntry("目标文件夹已变化，请重新选择")
            actual
        }

        fun captureDirectory(
            folder: File, volumes: List<Volume>, displayed: DirectoryTarget? = null
        ): MutationScope {
            if (volumes.isEmpty()) throw SecurityException()
            if (displayed != null && displayed.path != folder.path) throw StaleEntry()
            val folders = volumes.mapTo(linkedSetOf()) { it.dir }.apply { add(folder) }
            return MutationScope(
                volumes.associate { it.root to it.mediaName },
                directoryKeys(folders, volumes, displayed), selectedDirectory = folder
            )
        }

        fun capture(command: Command, volumes: List<Volume>, selection: MutationScope? = null): MutationScope {
            if (volumes.isEmpty()) throw SecurityException()
            selection?.verify(volumes)
            val paths = volumes.mapTo(linkedSetOf()) { it.dir }
            val sourceKeys = mutableMapOf<String, Any>()
            val displayed = when (command) {
                is Command.Create -> command.displayedTarget
                is Command.Files -> command.displayedTarget
                is Command.Incoming -> null
            }
            when (command) {
                is Command.Create -> {
                    if (displayed != null && displayed.path != command.parent.path) throw StaleEntry()
                    paths += command.parent
                }
                is Command.Incoming -> paths += command.parent
                is Command.Files -> {
                    if (displayed != null && displayed.path != command.destination?.path) throw StaleEntry()
                    if (command.op != Op.RESTORE && command.op != Op.PURGE) {
                        for (entry in command.entries) {
                            if (entry.identity.isNotBlank()) continue
                            if (selection != null) {
                                // Do not turn paste into another chance to capture a replacement.
                                selection.unkeyed[entry.path]?.let { sourceKeys[entry.path] = it }
                                continue
                            }
                            if (entry.readKey != null) {
                                sourceKeys[entry.path] = entry.readKey.physical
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
                directoryKeys(paths, volumes, displayed), sourceKeys,
                command.outputFolder
            )
        }
    }
}
