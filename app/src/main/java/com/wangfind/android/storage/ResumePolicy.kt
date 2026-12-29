package com.wangfind.android.storage

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import java.io.File

/**
 * This is a scheduling hint, never evidence of a file's existence. A restarted
 * process still walks the directory checkpoints and asks MediaStore for changes.
 * A cheap resume or incomplete verification must not renew the complete-check deadline.
 * Directory metadata proofs detect membership changes, not all in-place edits to deep
 * unwatched non-media files. Age-based checkpoint enumeration and periodic filesystem
 * compensation remain necessary; no immediate whole-volume consistency is promised.
 */
internal const val VERIFY_INTERVAL_MS = 30 * 60_000L
internal const val CHECKPOINT_INTERVAL_MS = 5 * 60_000L

internal class ResumePolicy(private val app: Context) {
    private val prefs by lazy { app.getSharedPreferences("resume-verification", Context.MODE_PRIVATE) }
    private fun boot(): Int = try {
        Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1)
    } catch (_: RuntimeException) {
        -1
    }

    // Require exactly the same mounted set. Never carry a removable mount across processes.
    fun recent(volumes: List<Volume>): Boolean {
        val primary = volumes.singleOrNull()?.takeIf { it.mediaName == "external_primary" } ?: return false
        return try {
            val boot = boot()
            boot >= 0 && prefs.getInt("boot", -1) == boot && prefs.getString("root", null) == primary.root &&
                recentVerification(prefs.getLong("elapsed", -1L), SystemClock.elapsedRealtime())
        } catch (_: RuntimeException) {
            false
        }
    }

    fun record(volumes: List<Volume>, elapsed: Long) {
        val primary = volumes.singleOrNull()?.takeIf { it.mediaName == "external_primary" }
        if (primary == null) return invalidate()
        prefs.edit().putInt("boot", boot()).putString("root", primary.root)
            .putLong("elapsed", elapsed).apply()
    }

    fun invalidate() = prefs.edit().clear().apply()
}

internal fun recentVerification(previous: Long, now: Long): Boolean =
    previous >= 0 && now >= previous && now - previous < VERIFY_INTERVAL_MS

/** Decide under the writer mutex. A preceding request may already have finished the work. */
internal fun resumeRequest(
    request: Request, initialized: Boolean, recent: Boolean, lastAudit: Long, now: Long
): Request {
    if (request.scope != Scope.FOREGROUND || !request.auditCheckpoints) return request
    val audit = !initialized || lastAudit < 0L || now < lastAudit || now - lastAudit >= CHECKPOINT_INTERVAL_MS
    if (!recent && audit) return request.copy(scope = Scope.VERIFY)
    // A failed complete audit cannot renew its deadline. A recent attempt can
    // still avoid repeating every checkpoint on each foreground callback; the
    // ordinary pass checks dirty folders, media and hot folders in the meantime.
    // A changed grant or remount sets initialized=false and bypasses cooldown.
    return request.copy(auditCheckpoints = recent && audit)
}

/**
 * A mutation may preempt reconciliation, but it must not discard unrelated directories.
 * Never replay a destructive index reset or trust a CLOSE_WRITE from before the edit.
 */
internal fun afterMutation(affected: Set<File>, interrupted: Request?): Request? {
    if (interrupted == null) {
        return if (affected.isEmpty()) null else Request(directories = affected.toSet())
    }
    val folders = affected + interrupted.directories + interrupted.closed.mapNotNull { File(it).parentFile }
    return interrupted.copy(
        scope = if (interrupted.scope == Scope.REBUILD) Scope.VERIFY else interrupted.scope,
        directories = folders, closed = emptySet(), confirmations = 0,
        shallow = interrupted.shallow && affected.isEmpty()
    )
}

/** Protected by SyncEngine's writer gate. Both inputs are immutable process snapshots. */
internal class RegistryFingerprint {
    private var rules: List<SourceRule>? = null
    private var apps: Map<String, String>? = null
    private var fingerprint = ""

    fun of(snapshot: List<SourceRule>, labels: Map<String, String>): String {
        if (snapshot !== rules || labels !== apps) {
            fingerprint = sourceRegistryStamp(snapshot, labels)
            rules = snapshot
            apps = labels
        }
        return fingerprint
    }
}
