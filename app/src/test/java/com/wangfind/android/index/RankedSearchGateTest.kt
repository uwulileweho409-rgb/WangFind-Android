package com.wangfind.android.index

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class, shadows = [SearchPlanDatabase::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class RankedSearchGateTest {
    @Test fun replacingTheDatabaseRecountsOnceBeforeUsingNewDeltas() = runBlocking<Unit> {
        val context: Context = ApplicationProvider.getApplicationContext()
        val name = "reopen-${UUID.randomUUID()}.db"
        check(!context.getDatabasePath(name).exists())
        try {
            pairedSearchIndex(context, name, deploy = true).use { index ->
                suspend fun verify(corpus: SearchPlanCorpus, expectCount: Boolean, extra: Int = 0): SearchPlanAttempt {
                    val case = corpus.normal.first()
                    val trace = SearchPlanAttempt(true, SearchPlanVariant.RANKED)
                    val result = withContext(searchAttempt.asContextElement(trace)) { case.read(index) }
                    check(result == case.expected && trace.blocked && trace.route == "full")
                    check(trace.observedRows == corpus.n.toLong() + extra)
                    check((trace.countNs > 0) == expectCount && (trace.countedDatabase != null) == expectCount)
                    return trace
                }
                val first = SearchPlanCorpus(16_384)
                first.build(index)
                val old = checkNotNull(verify(first, true).countedDatabase)
                verify(first, false)
                // Model the corruption handler closing the underlying handle. Keep
                // FileIndex, grants and helper alive while Android replaces the DB.
                old.close()
                check(!old.isOpen && context.deleteDatabase(name))
                context.getDatabasePath(name).writeBytes(ByteArray(8192) { 97 })
                check(!index.canResume(PLAN_ROOT))
                val second = SearchPlanCorpus(14_336)
                second.build(index)
                val replacement = checkNotNull(verify(second, true).countedDatabase)
                check(replacement !== old && replacement.isOpen)
                verify(second, false)
                val other = second.normal.first { it.name == "latin" }.expected.first()
                index.forget(other.path)
                verify(second, false, -1)
                val scan = index.begin(PLAN_ROOT, false)
                index.upsert(scan, listOf(other.copy(id = 0)))
                index.finish(scan, true)
                verify(second, false)
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test fun cancelledCountDoesNotBlockOtherReadsOrPublishAStaleEstimate() = runBlocking<Unit> {
        val context: Context = ApplicationProvider.getApplicationContext()
        val name = "scale-${UUID.randomUUID()}.db"
        check(!context.getDatabasePath(name).exists())
        val corpus = SearchPlanCorpus(16_384)
        val case = corpus.normal.first()
        val variant = SearchPlanVariant.RANKED
        try {
            FileIndex(context, name).use { corpus.build(it) }
            for (revoke in listOf(false, true)) {
                pairedSearchIndex(context, name).use { index ->
                    index.setRoots(case.roots)
                    val gate = SearchPlanGate(duringCount = true)
                    val attempt = SearchPlanAttempt(true, variant, gate = gate)
                    val active = async(Dispatchers.IO + searchAttempt.asContextElement(attempt)) { case.read(index) }
                    try {
                        check(gate.started.await(10, TimeUnit.SECONDS))
                        // The size hint is unknown and another read owns the counting lock.
                        // The unrestricted fallback must still finish before that lock is released.
                        check(case.read(index) == case.expected)
                        if (revoke) index.setRoots(emptySet()) else active.cancel()
                        check(gate.signal?.isCanceled == true)
                        index.setRoots(case.roots)
                    } finally {
                        gate.release.countDown()
                    }
                    check(runCatching { active.await() }.exceptionOrNull() is CancellationException)
                    check(attempt.observedRows == null && !attempt.fullRead)
                    repeat(2) { i ->
                        val trace = SearchPlanAttempt(true, variant)
                        val result = withContext(searchAttempt.asContextElement(trace)) { case.read(index) }
                        check(result == case.expected && trace.route == "recent")
                        check(trace.observedRows == corpus.n.toLong() && (trace.countNs > 0) == (i == 0))
                    }
                }
            }
        } finally {
            context.deleteDatabase(name)
        }
    }
}
