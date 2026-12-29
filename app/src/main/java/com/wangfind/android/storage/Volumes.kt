package com.wangfind.android.storage

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.system.Os
import android.system.OsConstants
import androidx.core.content.ContextCompat
import com.wangfind.android.model.DirectoryTarget
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale

data class Volume(val dir: File, val label: String, val mediaName: String) {
    val root: String get() = dir.path
}

object Volumes {
    val legacyPermissions = arrayOf(
        Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE
    )

    fun granted(context: Context): Boolean = try {
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else legacyPermissions.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
    } catch (_: IndexOutOfBoundsException) {
        // Android 12 Environment.isExternalStorageManager() reads getExternalDirs()[0].
        // While the primary volume is absent, no data or operation should remain available.
        false
    } catch (_: SecurityException) {
        false
    } catch (_: IllegalStateException) {
        false
    }

    @Suppress("DEPRECATION")
    fun list(context: Context): List<Volume> {
        if (!granted(context)) return emptyList()
        val volumes = mutableListOf<Volume>()
        if (Build.VERSION.SDK_INT >= 30) {
            val manager = context.getSystemService(Context.STORAGE_SERVICE) as StorageManager
            for (v in manager.storageVolumes) {
                if (v.state != Environment.MEDIA_MOUNTED && v.state != Environment.MEDIA_MOUNTED_READ_ONLY) continue
                val dir = v.directory ?: continue
                val id = v.mediaStoreVolumeName ?: v.uuid?.lowercase(Locale.ROOT) ?: "external_primary"
                val name = if (v.isPrimary) "内部存储" else v.getDescription(context)
                volumes += Volume(dir, name, id)
            }
        } else {
            volumes += Volume(Environment.getExternalStorageDirectory(), "内部存储", "external")
            context.getExternalFilesDirs(null).filterNotNull().forEach { files ->
                // <volume>/Android/data/<package>/files
                val root = files.parentFile?.parentFile?.parentFile?.parentFile ?: return@forEach
                volumes += Volume(root, "外部存储 · ${root.name}", "external")
            }
        }
        val canonical = volumes.mapNotNull { v ->
            try {
                val root = v.dir.canonicalFile
                if (root.parentFile == null || !root.isDirectory || !root.canRead()) null else v.copy(dir = root)
            } catch (_: IOException) {
                null
            }
        }.distinctBy { it.root }
        return canonical.filter { v ->
            canonical.none { outer -> outer !== v && Boundaries.within(v.root, outer.root) }
        }
    }
}

object Boundaries {
    fun within(path: String, root: String): Boolean = path == root || path.startsWith("$root/")

    fun internal(name: String): Boolean {
        val n = name.lowercase(Locale.ROOT)
        return n == ".wangfind-trash" || n.startsWith(".wangfind-work-")
    }

    /** Guard both UI reads and URI exports. A stored path is never proof of access. */
    fun checked(file: File, volumes: List<Volume>, allowRoot: Boolean = true): File {
        checkedAttributes(file, volumes, allowRoot)
        return file
    }

    internal fun checkedAttributes(file: File, volumes: List<Volume>, allowRoot: Boolean): BasicFileAttributes {
        val path = file.path
        val volume = volumes.filter { within(path, it.root) }.minByOrNull { it.root.length }
            ?: throw SecurityException()
        if (!file.isAbsolute || !allowRoot && path == volume.root) throw SecurityException()
        val relative = path.removePrefix(volume.root).trimStart('/')
        if (relative.isNotEmpty()) {
            val components = relative.split('/')
            if (components.any { it == "." || it == ".." || it.isEmpty() || internal(it) || '\u0000' in it }) {
                throw SecurityException()
            }
            if (components.first().equals("Android", true) &&
                components.getOrNull(1)?.lowercase(Locale.ROOT) in setOf("data", "obb", "sandbox")) {
                throw SecurityException()
            }
            var p = volume.dir
            for (component in components) {
                p = File(p, component)
                if (Files.isSymbolicLink(p.toPath())) throw SecurityException()
            }
        }
        if (file.canonicalPath != path) throw IOException("路径已失效")
        // exists() conflates ENOENT with access and device failures. Keep the
        // platform's typed error, without ever using its path as the UI text.
        val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (attrs.isSymbolicLink) throw SecurityException()
        return attrs
    }

    /** Avoid entering protected subtrees or special filesystem objects during enumeration. */
    fun skipChild(volume: Volume, file: File): Boolean =
        internal(file.name) ||
            (file.parent.equals(volume.root + "/Android", ignoreCase = true) &&
                file.name.lowercase(Locale.ROOT) in setOf("data", "obb", "sandbox"))

    fun stat(file: File): Facts? = facts(Os.lstat(file.path))

    /** Reuse the listing's lstat. If it lacks an inode, require a verifiable NIO device/inode pair. */
    internal fun directoryTarget(folder: File, volume: Volume, facts: Facts): DirectoryTarget? {
        if (!facts.directory) return null
        val key = facts.identity.ifBlank {
            try {
                val attributes = Files.readAttributes(
                    folder.toPath(), "unix:dev,ino,isDirectory", LinkOption.NOFOLLOW_LINKS
                )
                val inode = (attributes["ino"] as? Number)?.toLong() ?: return null
                val device = (attributes["dev"] as? Number)?.toLong() ?: return null
                if (inode <= 0L || attributes["isDirectory"] != true) return null
                "$device:$inode"
            } catch (_: IOException) {
                return null
            } catch (_: SecurityException) {
                return null
            } catch (_: UnsupportedOperationException) {
                return null
            } catch (_: IllegalArgumentException) {
                return null
            }
        }
        return DirectoryTarget(folder.path, volume.root, volume.mediaName, key)
    }

    internal fun facts(attrs: android.system.StructStat): Facts? {
        val isDirectory = OsConstants.S_ISDIR(attrs.st_mode)
        if (!isDirectory && !OsConstants.S_ISREG(attrs.st_mode)) return null
        val key = if (attrs.st_ino > 0 && (isDirectory || attrs.st_nlink == 1L)) {
            "${attrs.st_dev}:${attrs.st_ino}"
        } else ""
        val time = if (Build.VERSION.SDK_INT >= 27) {
            attrs.st_mtim.tv_sec * 1000L + attrs.st_mtim.tv_nsec / 1_000_000L
        } else attrs.st_mtime * 1000L
        return Facts(isDirectory, attrs.st_size, time, key)
    }
}
