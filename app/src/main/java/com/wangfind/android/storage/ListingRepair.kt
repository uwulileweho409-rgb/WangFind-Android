package com.wangfind.android.storage

import com.wangfind.android.model.Entry
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * After rendering an indexed page, generate hints for the single scanner writer.
 * No row is removed on a failed stat. Only a complete enumeration of the nearest
 * readable parent under the current grant can retire an absent path or subtree.
 */
internal suspend fun staleParents(
    entries: List<Entry>, volumes: List<Volume>, granted: () -> Boolean
): Set<File> {
    val context = currentCoroutineContext()
    val mounted = volumes.associateBy { it.root }
    val parents = linkedSetOf<File>()
    val checked = hashSetOf<File>()
    for (entry in entries) {
        context.ensureActive()
        if (parents.size == 16) break
        val volume = mounted[entry.root] ?: continue
        val path = File(entry.path)
        if (path.path != entry.path || !path.isAbsolute || path == volume.dir ||
            !Boundaries.within(path.path, volume.root)) continue
        val relative = path.path.removePrefix(volume.root + "/").split('/')
        if (relative.any { it.isEmpty() || it == "." || it == ".." || '\u0000' in it || Boundaries.internal(it) }) continue
        try {
            var dir = volume.dir
            for ((position, part) in relative.withIndex()) {
                context.ensureActive()
                if (dir in parents) break
                val child = File(dir, part)
                if (Boundaries.skipChild(volume, child)) break
                if (dir !in checked) {
                    if (!granted()) return emptySet()
                    Boundaries.checked(dir, listOf(volume))
                    if (!dir.isDirectory || !dir.canRead()) break
                    checked.add(dir)
                }
                // A regular file in place of a former ancestor also invalidates
                // the indexed path. Recheck its parent without entering the file.
                if (Files.notExists(child.toPath(), NOFOLLOW_LINKS) ||
                    position < relative.lastIndex && child !in checked &&
                    Files.isRegularFile(child.toPath(), NOFOLLOW_LINKS)) {
                    parents.add(dir)
                    break
                }
                if (position == relative.lastIndex) {
                    // A surviving pathname can now hold a different object.
                    // Compare only available observations; schedule its parent
                    // for authoritative reconciliation, never remove a row here.
                    val attrs = Files.readAttributes(child.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                    // Use the same time source as Scanner. On API 26 (and some
                    // providers) lstat has whole seconds while NIO reports ms.
                    // Never round a newer precise timestamp or ignore size/identity.
                    val nioTime = attrs.lastModifiedTime().toMillis()
                    val facts = if (entry.identity.isNotBlank() ||
                        entry.modified > 0L && nioTime != entry.modified) {
                        runCatching { Boundaries.stat(child) }.getOrNull()
                    } else null
                    // A zero timestamp does not invalidate a recorded byte count.
                    // Keep path-only hints distinct from indexed empty files.
                    val sizeKnown = entry.size > 0L || entry.modified > 0L || entry.id > 0L ||
                        entry.confirmed > 0L || entry.identity.isNotBlank()
                    val changed = attrs.isSymbolicLink || entry.dir != attrs.isDirectory ||
                        entry.modified > 0L && (facts?.modified ?: nioTime) != entry.modified ||
                        !entry.dir && sizeKnown && attrs.size() != entry.size
                    val replaced = entry.identity.isNotBlank() && facts != null &&
                        facts.identity.isNotBlank() && facts.identity != entry.identity
                    if (changed || replaced) parents.add(dir)
                    break
                }
                dir = child
            }
        } catch (_: SecurityException) {
            // Missing access is not proof of absence.
        } catch (_: IOException) {
            // Another writer may have moved a directory while checking this page.
        }
    }
    return if (granted()) parents else emptySet()
}
