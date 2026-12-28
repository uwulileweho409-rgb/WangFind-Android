package com.wangfind.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * One gate for the application process, shared by activities and background starts. A delayed
 * enqueue is disposable. An already submitted operation must finish before the next one starts,
 * and a withdrawal must reach WorkManager even when a new grant follows it immediately.
 */
internal class MaintenanceGate(
    private val scope: CoroutineScope,
    private val stillGranted: () -> Boolean,
    private val reconcile: suspend (Boolean) -> Unit,
    private val settle: suspend () -> Unit = { delay(3_000) }
) {
    private var requested: Boolean? = null
    private var timer: Job? = null
    private var tail: Job? = null
    @Volatile private var revision = 0L

    /** A foreground callback only posts work. It never waits for the database or the timer. */
    @Synchronized
    fun update(granted: Boolean, fromWorker: Boolean = false): Job {
        if (requested == granted) {
            // WorkManager is already running if it delivered a background job.
            if (fromWorker && !granted) timer?.cancel()
            return checkNotNull(tail)
        }
        val first = requested == null
        requested = granted
        val token = ++revision
        timer?.cancel()
        val wait = if (!fromWorker && (first || granted)) scope.launch { settle() } else null
        timer = wait
        val previous = tail
        return scope.launch {
            previous?.join()
            wait?.join()
            if (granted && token != revision) return@launch
            try {
                // The user can revoke permission in Settings while the app is in the background.
                val enable = granted && stillGranted()
                if (granted && !enable) remember(token, false)
                reconcile(enable)
            } catch (cancelled: CancellationException) {
                remember(token, null)
                throw cancelled
            } catch (_: Exception) {
                // Storage pressure or a scheduler outage must not crash the app or block the next
                // foreground retry. The observer and foreground scan are independent of this gate.
                remember(token, null)
            }
        }.also { tail = it }
    }

    @Synchronized
    private fun remember(token: Long, state: Boolean?) {
        if (token == revision) requested = state
    }
}
