package com.wangfind.android.index

import com.wangfind.android.model.Sort
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope

/**
 * The test never pauses the SQLite worker. The observer only requests cancellation after
 * seeing an actual native CursorWindow fill on the query worker. A request which races a
 * normal return belongs to the miss count and is never reported as a fast cancellation.
 */
internal object IndexStressCancellation {
    suspend fun measure(
        index: FileIndex, corpus: IndexStressCorpus, report: IndexStressMetrics, revoke: Boolean
    ) = supervisorScope {
        val label = if (revoke) "revoke" else "supersede"
        val requests = ArrayList<Long>()
        val completed = ArrayList<Long>()
        val following = ArrayList<Long>()
        var attempts = 0
        var missedFrame = 0
        var raced = 0
        val next = corpus.terms.single { it.label == "initials" }
        while (completed.size < 21 && attempts < 63) {
            attempts++
            val thread = CompletableFuture<Thread>()
            val returned = AtomicBoolean()
            val task = async(Dispatchers.IO) {
                thread.complete(Thread.currentThread())
                val result = index.search("毕业设计", Sort.TYPE, corpus.page)
                returned.set(true)
                result
            }
            val worker = thread.get(10, TimeUnit.SECONDS)
            val expiry = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            var active = false
            while (!returned.get() && !task.isCompleted && System.nanoTime() < expiry) {
                if (worker.stackTrace.any {
                        it.isNativeMethod && it.className.contains("SQLite") &&
                            it.methodName.contains("executeForCursorWindow", ignoreCase = true)
                    }) {
                    active = true
                    break
                }
                LockSupport.parkNanos(120_000)
            }
            if (!active) {
                missedFrame++
                val page = task.await()
                check(page.map { it.id } == (1L..corpus.page.toLong()).toList())
                continue
            }
            val start = System.nanoTime()
            if (revoke) index.setRoots(emptySet()) else task.cancel()
            val request = System.nanoTime() - start
            val failure = runCatching { task.await() }.exceptionOrNull()
            val done = System.nanoTime() - start
            if (revoke) {
                check(index.search("bysj", Sort.NEWEST, corpus.page).isEmpty())
                index.setRoots(setOf(corpus.root))
            }
            if (failure != null && failure !is CancellationException) throw failure
            if (failure == null || returned.get()) {
                raced++
                continue
            }
            check(task.isCancelled)
            requests.add(request)
            completed.add(done)
            following.add(corpus.checkPage(index, next))
        }
        report.line("# cancellation case=$label attempts=$attempts native=${completed.size} " +
            "missed_frame=$missedFrame raced_return=$raced")
        // No early-dispatch timings are substituted on hosts without an observable native stack.
        check(completed.size == 21) { "Not enough running SQLite queries observed for $label" }
        report.samples("cancel_request", label, requests)
        report.samples("cancel_join", label, completed)
        report.samples("next_query", label, following)
    }
}
