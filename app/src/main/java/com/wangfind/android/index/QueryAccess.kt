package com.wangfind.android.index

import android.os.CancellationSignal
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * One snapshot per read. A volume change interrupts SQLite immediately, including
 * the time spent filling a CursorWindow. Cancellation callbacks run outside the
 * bookkeeping lock and the caller's dispatcher rechecks the grant on resume.
 */
internal class QueryAccess {
    private val lock = Any()
    private val reading = mutableSetOf<CancellationSignal>()
    @Volatile var current = Grants(emptyList())
        private set

    fun replace(roots: List<String>, force: Boolean = false) {
        val pending = synchronized(lock) {
            if (!force && current.roots == roots) return
            val old = reading.toList()
            reading.clear()
            current = Grants(roots)
            old
        }
        for (signal in pending) signal.cancel()
    }

    private fun verify(expected: Grants) {
        if (current !== expected) throw CancellationException("存储授权已变化")
    }

    suspend fun <T> read(block: (Grants, CancellationSignal) -> T): T {
        val snapshot = current
        val value = withContext(Dispatchers.IO) {
            suspendCancellableCoroutine<T> { waiter ->
                val signal = CancellationSignal()
                waiter.invokeOnCancellation { signal.cancel() }
                try {
                    synchronized(lock) {
                        verify(snapshot)
                        reading.add(signal)
                    }
                    signal.throwIfCanceled()
                    val result = block(snapshot, signal)
                    verify(snapshot)
                    waiter.resume(result)
                } catch (error: Exception) {
                    val failure = if (current === snapshot) error else CancellationException("存储授权已变化")
                    waiter.resumeWithException(failure)
                } finally {
                    synchronized(lock) { reading.remove(signal) }
                }
            }
        }
        verify(snapshot)
        return value
    }
}
