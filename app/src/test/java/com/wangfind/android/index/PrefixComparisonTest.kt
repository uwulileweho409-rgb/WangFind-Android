package com.wangfind.android.index

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.model.Sort
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** Set WF_PREFIX_ROWS=100000,500000 for the paired experiment. The default checks both routes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class, shadows = [PrefixProbeDatabase::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class PrefixComparisonTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test fun compareOrderedWindows() = runBlocking<Unit> {
        val selected = System.getenv("WF_PREFIX_ROWS")?.takeIf { it.isNotBlank() }
            ?.split(',')?.map { it.trim().toInt() }?.distinct()
        require(selected == null || selected.all { it in setOf(10_000, 100_000, 500_000) })
        for (n in selected ?: listOf(2048)) {
            val name = "prefix-${UUID.randomUUID()}.db"
            check(!context.getDatabasePath(name).exists())
            try {
                FileIndex(context, name) { false }.use { index ->
                    val plans = PrefixCorpus(n).prepare(index)
                    val report = StringBuilder()
                    IndexDatabase(context, name).use { helper ->
                        val db = helper.readableDatabase
                        check(helper.fts)
                        db.rawQuery("SELECT sqlite_version(), COUNT(*) FROM files", null).use {
                            check(it.moveToFirst() && it.getInt(1) == n)
                            report.appendLine("# rows=$n android=31 sqlite=${it.getString(0)} fts4=true " +
                                "os=${System.getProperty("os.name")} arch=${System.getProperty("os.arch")} " +
                                "jdk=${System.getProperty("java.version")} cores=${Runtime.getRuntime().availableProcessors()}")
                        }
                    }
                    index.setRoots(emptySet())
                    check(index.search("资料", Sort.NEWEST, 73).isEmpty())
                    val full = selected != null
                    report.appendLine("case\tsort\tlimit\toffset\trows\tbase_window\tdot_window\tbase_hits\t" +
                        "dot_hits\tbase_fts\tdot_fts\tfirst\tbase_ns\tdot_ns")
                    for ((i, plan) in plans.withIndex()) {
                        val case = plan.case
                        index.setRoots(case.roots)
                        val baseline = mutableListOf<Long>()
                        val candidate = mutableListOf<Long>()
                        val repeats = if (full && case.label != "cancel") 21 else 2
                        val warmups = if (full) 2 else 0
                        // AB, BA, AB, ... on one SQLite connection pool. Alternate the starting
                        // variant between cases. Assertions and this bookkeeping are untimed.
                        for (pair in -warmups until repeats) {
                            for (position in 0..1) {
                                val dot = (i + pair + position) % 2 != 0
                                val elapsed = PrefixProbe(plan, dot).measure(index)
                                if (pair >= 0) (if (dot) candidate else baseline).add(elapsed)
                            }
                        }
                        report.appendLine(listOf(case.label, case.sort, case.limit, case.offset, plan.page.size,
                            case.original, case.candidate, plan.originalHits, plan.candidateHits,
                            plan.needsFts(false), plan.needsFts(true), if (i % 2 == 0) "base" else "dot",
                            baseline.joinToString(","), candidate.joinToString(",")).joinToString("\t"))
                    }
                    if (full) {
                        val slow = plans.single { it.case.label == "cancel" }
                        val next = plans.single { it.case.label == "dense" }
                        index.setRoots(prefixRoots)
                        for (revoke in listOf(false, true)) {
                            for (dot in listOf(false, true)) cancel(index, slow, next, dot, revoke, report)
                        }
                        report.appendLine("# complete rows=$n")
                        val app = if (File("src/main").isDirectory) File(".") else File("app")
                        val dir = File(app, "build/reports/index")
                        check(dir.mkdirs() || dir.isDirectory)
                        File(dir, "prefix-$n.tsv").writeText(report.toString())
                    }
                }
            } finally {
                context.deleteDatabase(name)
            }
        }
    }

    /** Observe an actual native fallback fill. Neither a missed frame nor a normal return is a cancellation. */
    private suspend fun cancel(
        index: FileIndex, slow: PrefixPlan, next: PrefixPlan, dot: Boolean, revoke: Boolean,
        report: StringBuilder
    ) = supervisorScope {
        val joined = mutableListOf<Long>()
        var missed = 0
        var raced = 0
        while (joined.size < 21 && missed + raced + joined.size < 63) {
            val probe = PrefixProbe(slow, dot)
            val task = async(Dispatchers.IO) { probe.measure(index) }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            var observed = false
            while (!task.isCompleted && System.nanoTime() < deadline) {
                if (probe.ftsWorker?.stackTrace?.any {
                        it.isNativeMethod && "SQLite" in it.className &&
                            it.methodName.contains("executeForCursorWindow", ignoreCase = true)
                    } == true) {
                    observed = true
                    break
                }
                LockSupport.parkNanos(120_000)
            }
            if (!observed) {
                task.await()
                missed++
                continue
            }
            val started = System.nanoTime()
            if (revoke) index.setRoots(emptySet()) else task.cancel()
            val failure = runCatching { task.await() }.exceptionOrNull()
            val elapsed = System.nanoTime() - started
            if (revoke) {
                check(next.case.search(index).isEmpty())
                index.setRoots(prefixRoots)
            }
            if (failure != null && failure !is CancellationException) throw failure
            if (failure == null || !probe.verifiedCancellation()) {
                raced++
                continue
            }
            check(task.isCancelled)
            joined.add(elapsed)
            PrefixProbe(next, dot).measure(index)
        }
        check(joined.size == 21) { "Insufficient native cancellation samples, missed=$missed raced=$raced" }
        report.appendLine("# cancel dot=$dot revoke=$revoke missed=$missed raced=$raced " +
            "join_ns=${joined.joinToString(",")}")
        Unit
    }
}
