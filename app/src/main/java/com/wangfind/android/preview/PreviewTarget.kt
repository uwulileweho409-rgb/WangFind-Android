package com.wangfind.android.preview

import android.content.Context
import android.content.Intent
import com.wangfind.android.Event
import com.wangfind.android.WangFind
import com.wangfind.android.archive.ArchiveActivity
import com.wangfind.android.storage.Boundaries
import com.wangfind.android.storage.Facts
import com.wangfind.android.storage.StaleEntry
import com.wangfind.android.storage.Volume
import com.wangfind.android.storage.Volumes
import java.io.File
import java.util.Locale
import java.util.UUID

/** The original selection survives rotation, PDF paging and retries. Never bind to a new occupant. */
internal class PreviewTarget private constructor(
    val path: String, private val root: String, private val medium: String,
    val generation: Long, val facts: Facts
) {
    fun volumes(app: WangFind): List<Volume> {
        if (generation != app.storageGrants.generation.value) throw SecurityException()
        val mounted = Volumes.list(app).singleOrNull { it.root == root && it.mediaName == medium }
            ?: throw SecurityException()
        return listOf(mounted)
    }

    /** MediaStore can block. Recheck the decision before reading and before releasing the result. */
    fun check(app: WangFind, file: File) {
        if (!Volumes.granted(app) || generation != app.storageGrants.generation.value) throw SecurityException()
        if (path != file.path || facts != Boundaries.stat(file)) throw StaleEntry()
    }

    companion object {
        // Grant generations restart at zero with a new process. A restored task from
        // an earlier process must ask the user to open the file again.
        private val generationKey = "preview." + UUID.randomUUID()

        fun intent(context: Context, event: Event.Preview): Intent? {
            val entry = event.target ?: return null
            val grant = event.generation ?: return null
            val medium = event.mediaName?.takeIf { it.isNotBlank() } ?: return null
            val file = File(event.path)
            if (event.path != entry.path || entry.name != file.name || entry.identity.isBlank() ||
                entry.root.isBlank() || !Boundaries.within(entry.path, entry.root) ||
                entry.dir || entry.pending || entry.incompatible) return null
            val archive = file.extension.lowercase(Locale.ROOT) in setOf("zip", "apk", "jar")
            val reader = if (archive) ArchiveActivity::class.java else PreviewActivity::class.java
            return Intent(context, reader).putExtra("path", entry.path).putExtra("root", entry.root)
                .putExtra("medium", medium).putExtra("identity", entry.identity)
                .putExtra("size", entry.size).putExtra("modified", entry.modified)
                .putExtra(generationKey, grant)
        }

        fun from(intent: Intent): PreviewTarget? {
            val grant = intent.getLongExtra(generationKey, -1)
            val bytes = intent.getLongExtra("size", -1)
            if (grant < 0 || bytes < 0 || !intent.hasExtra("modified")) return null
            return PreviewTarget(
                intent.getStringExtra("path") ?: return null,
                intent.getStringExtra("root") ?: return null,
                intent.getStringExtra("medium") ?: return null, grant,
                Facts(false, bytes, intent.getLongExtra("modified", 0),
                    intent.getStringExtra("identity")?.takeIf { it.isNotBlank() } ?: return null)
            )
        }
    }
}
