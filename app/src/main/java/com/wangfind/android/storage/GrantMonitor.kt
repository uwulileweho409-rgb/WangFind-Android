package com.wangfind.android.storage

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * One observer for the process. A system picker or a conflict can outlive an Activity's STARTED
 * state. By the time a callback reaches us, Android can already report a fresh grant. Therefore
 * each change retires previous confirmations, independently of the currently observed mode.
 *
 * Uses only the app's own op. A vendor may not support notifications. Lifecycle checks,
 * volume identity checks and every delivery-time permission check remain mandatory.
 */
internal class GrantMonitor(context: Context, private val retire: () -> Unit) : AutoCloseable {
    private val app = context.applicationContext
    private val changes = MutableStateFlow(0L)
    val generation = changes.asStateFlow()
    private val listener = AppOpsManager.OnOpChangedListener { _, owner -> changed(owner) }
    @Volatile private var closed = false
    private var watching: AppOpsManager? = null

    init {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                val op = AppOpsManager.permissionToOp(Manifest.permission.MANAGE_EXTERNAL_STORAGE)
                if (op != null) {
                    watching = app.getSystemService(AppOpsManager::class.java)?.also {
                        it.startWatchingMode(op, app.packageName, listener)
                    }
                }
            } catch (_: RuntimeException) {
                // OEMs can reject access observation. No polling, no extra permission.
            }
        }
    }

    internal fun changed(owner: String?) {
        if (closed || (owner != null && owner != app.packageName)) return
        // Invalidate handoffs before retiring queue items (which may contend on a lock).
        changes.update { it + 1L }
        retire()
    }

    override fun close() {
        closed = true
        try {
            watching?.stopWatchingMode(listener)
        } catch (_: RuntimeException) {
            // The system service can already have dropped the registration.
        } finally {
            watching = null
        }
    }
}
