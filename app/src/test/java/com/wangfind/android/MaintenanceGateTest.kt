package com.wangfind.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

/** No scheduler database or device permissions are touched. The clock is a controllable latch. */
class MaintenanceGateTest {
    private fun scenario(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        withTimeout(5_000L, block)
    }

    @Test fun manyResumesAndRotationsRetainOneInitialTimerAndOneSubmission() = scenario {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val calls = mutableListOf<Boolean>()
        var timers = 0
        var reads = 0
        val gate = MaintenanceGate(this, { reads++; true }, { calls.add(it) }) {
            timers++
            entered.complete(Unit)
            release.await()
        }
        val first = gate.update(true)
        entered.await()
        repeat(100) { assertSame(first, gate.update(true)) }
        assertTrue(calls.isEmpty())
        assertEquals(0, reads)
        release.complete(Unit)
        first.join()
        repeat(100) { assertSame(first, gate.update(true)) }
        assertEquals(1, timers)
        assertEquals(1, reads)
        assertEquals(listOf(true), calls)
    }

    @Test fun aColdDeniedStartDefersCancellationAndRemovesAnOlderProcessesSchedule() = scenario {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val calls = mutableListOf<Boolean>()
        val gate = MaintenanceGate(this, { error("a denial does not need a grant probe") }, { calls.add(it) }) {
            entered.complete(Unit)
            release.await()
        }
        val first = gate.update(false)
        entered.await()
        assertTrue(calls.isEmpty())
        release.complete(Unit)
        first.join()
        assertSame(first, gate.update(false))
        assertEquals(listOf(false), calls)
    }

    @Test fun aBackgroundWorkerAlreadyHasWorkManagerAndCanCancelWithoutAnyUiDelay() = scenario {
        val calls = mutableListOf<Boolean>()
        val gate = MaintenanceGate(this, { false }, { calls.add(it) }) { error("unexpected timer") }
        gate.update(false, fromWorker = true).join()
        gate.update(false).join()
        assertEquals(listOf(false), calls)
    }

    @Test fun workerDenialReleasesAnExistingInitialTimerWithoutSubmittingTwice() = scenario {
        val waiting = CompletableDeferred<Unit>()
        val calls = mutableListOf<Boolean>()
        val gate = MaintenanceGate(this, { false }, { calls.add(it) }) {
            waiting.complete(Unit)
            CompletableDeferred<Unit>().await()
        }
        val first = gate.update(false)
        waiting.await()
        val now = gate.update(false, fromWorker = true)
        assertSame(first, now)
        now.join()
        assertEquals(listOf(false), calls)
    }

    @Test fun revokeBeforeFirstSubmissionDiscardsTheEnqueueAndCancelsAnyOldWork() = scenario {
        val entered = CompletableDeferred<Unit>()
        val calls = mutableListOf<Boolean>()
        val gate = MaintenanceGate(this, { true }, { calls.add(it) }) {
            entered.complete(Unit)
            CompletableDeferred<Unit>().await()
        }
        gate.update(true)
        entered.await()
        gate.update(false).join()
        assertEquals(listOf(false), calls)
    }

    @Test fun revokeThenRegrantDuringAnInFlightOperationKeepsCancellationInOrder() = scenario {
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val calls = mutableListOf<Boolean>()
        val gate = MaintenanceGate(this, { true }, {
            calls.add(it)
            if (calls.size == 1) {
                started.complete(Unit)
                finish.await()
            }
        }) {}
        gate.update(true)
        started.await()
        gate.update(false)
        val last = gate.update(true)
        yield()
        assertEquals(listOf(true), calls)
        finish.complete(Unit)
        last.join()
        assertEquals(listOf(true, false, true), calls)
        assertSame(last, gate.update(true))
    }

    @Test fun systemDenialDuringDelayCancelsAndAllowsNextGrantEvenWithoutAListener() = scenario {
        val calls = mutableListOf<Boolean>()
        var permission = true
        val firstTimer = CompletableDeferred<Unit>()
        val gate = MaintenanceGate(this, { permission }, { calls.add(it) }) { firstTimer.await() }
        val pending = gate.update(true)
        permission = false
        firstTimer.complete(Unit)
        pending.join()
        assertEquals(listOf(false), calls)
        permission = true
        gate.update(true).join()
        assertEquals(listOf(false, true), calls)
    }

    @Test fun aSchedulerFailureCanRetryOnTheNextForegroundWithoutSpinning() = scenario {
        val calls = mutableListOf<Boolean>()
        val gate = MaintenanceGate(this, { true }, {
            calls.add(it)
            if (calls.size == 1) throw IllegalStateException("synthetic scheduler outage")
        }) {}
        gate.update(true).join()
        assertEquals(listOf(true), calls)
        val retry = gate.update(true)
        retry.join()
        assertSame(retry, gate.update(true))
        assertEquals(listOf(true, true), calls)
    }

    @Test fun lossOfAProcessDoesNotPersistPendingTimersOrSuppressTheNextStartup() = scenario {
        val calls = mutableListOf<Boolean>()
        val isolated = Job(coroutineContext[Job])
        val waiting = CompletableDeferred<Unit>()
        val old = MaintenanceGate(CoroutineScope(coroutineContext + isolated), { true }, { calls.add(it) }) {
            waiting.complete(Unit)
            CompletableDeferred<Unit>().await()
        }
        old.update(true)
        waiting.await()
        isolated.cancelAndJoin()
        val replacement = MaintenanceGate(this, { true }, { calls.add(it) }) {}
        replacement.update(true).join()
        assertEquals(listOf(true), calls)
    }
}
