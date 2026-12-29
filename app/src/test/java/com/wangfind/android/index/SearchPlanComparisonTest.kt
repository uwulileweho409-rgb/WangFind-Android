package com.wangfind.android.index

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** WF_SEARCH_PLAN_ROWS=100000,500000 enables paired, same-database measurements. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class, shadows = [SearchPlanDatabase::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class SearchPlanComparisonTest {
    @Test fun boundedFtsAndFullFallback() = SearchPlanComparison(SearchPlanVariant.RECENT).run()
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class, shadows = [SearchPlanDatabase::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class SearchPlanGuardTest {
    @Test fun boundedFtsWithOlderExceptions() = SearchPlanComparison(SearchPlanVariant.GUARDED).run()
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class, shadows = [SearchPlanDatabase::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class SearchPlanStrictTest {
    @Test fun requirePostingsForPromotedIds() = SearchPlanComparison(SearchPlanVariant.STRICT).run()
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class, shadows = [SearchPlanDatabase::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class SearchPlanStreamTest {
    @Test fun matchOnceAcrossBothIdRanges() = SearchPlanComparison(SearchPlanVariant.STREAM).run()
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class, shadows = [SearchPlanDatabase::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class SearchPlanRankedTest {
    @Test fun coverTheChronologicalPrefixRegardlessOfIdOrder() =
        SearchPlanComparison(SearchPlanVariant.RANKED).run()
}

private class SearchPlanComparison(private val variant: SearchPlanVariant) {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val cross = variant == SearchPlanVariant.STREAM && System.getenv("WF_SEARCH_PLAN_CROSS") == "true"
    private val variants = if (cross) listOf(SearchPlanVariant.STRICT, variant) else listOf(variant)

    private val deploy = variant == SearchPlanVariant.RANKED && !System.getenv("WF_SEARCH_PLAN_ROWS").isNullOrBlank()
    private var physicalRows = 0L
    private val runId = UUID.randomUUID()
    private val blocked get() = deploy && physicalRows < 500_000L

    fun run() = runBlocking<Unit> {
        val selected = System.getenv("WF_SEARCH_PLAN_ROWS")?.takeIf { it.isNotBlank() }
            ?.split(',')?.map { it.trim().toInt() }?.distinct()
        require(selected == null || selected.all { it in setOf(100_000, 500_000) })
        for (n in selected ?: listOf(16_384)) {
            val name = "plan-${UUID.randomUUID()}.db"
            check(!context.getDatabasePath(name).exists())
            try {
                val corpus = SearchPlanCorpus(n)
                val reports = variants.associateWith { StringBuilder() }
                val schedule = if (cross) " cross=${UUID.randomUUID()} order=ASAT,TASA,ATAS,SATA" else ""
                val reps = if (selected == null) 2 else 21
                physicalRows = n.toLong()
                pairedSearchIndex(context, name, deploy).use { index ->
                    corpus.build(index)
                    IndexDatabase(context, name).use { helper ->
                        val db = helper.writableDatabase
                        check(helper.fts)
                        val meta = db.rawQuery("SELECT sqlite_version(), COUNT(*) FROM files", null).use {
                            check(it.moveToFirst() && it.getInt(1) == n)
                            "# rows=$n android=31 sqlite=${it.getString(0)} fts4=true " +
                                "os=${System.getProperty("os.name")} arch=${System.getProperty("os.arch")} " +
                                "jdk=${System.getProperty("java.version")} cores=${Runtime.getRuntime().availableProcessors()}"
                        }
                        val first = corpus.normal.first()
                        for ((arm, report) in reports) {
                            val explain = SearchPlanAttempt(true, arm, explain = true)
                            measure(index, first, explain)
                            check("VIRTUAL TABLE INDEX" in explain.plan)
                            if (!blocked) check("COVERING INDEX by_event" in explain.plan)
                            val path = if (deploy) {
                                " implementation=FileIndex run=$runId minimum_rows=${RankedSearch.MIN_ROWS}" +
                                    " count_ns=${explain.countNs}"
                            } else ""
                            report.appendLine("$meta variant=${arm.tag}$schedule$path")
                            report.appendLine("# plan=${explain.plan}")
                            report.appendLine("case\toffset\trows\thead_hits\trecent_hits\tbase_route\ttrial_route\t" +
                                "first\tbase_ns\ttrial_ns")
                        }
                        var number = 0
                        for (case in corpus.normal) compare(index, case, number++, reps, reports)
                        if (variant == SearchPlanVariant.RANKED) {
                            compare(index, corpus.commonWithSize(), number++, reps, reports)
                        }
                        for ((arm, report) in reports) {
                            cancel(index, first, false, arm)
                            cancel(index, first, true, arm)
                            report.appendLine("# cancelled supersede=true revoke=true")
                        }
                        for (case in corpus.timelines(db, variant)) {
                            compare(index, case, number++, reps, reports)
                            if (case.name == "late_tail") {
                                cancel(index, case, false, variant, afterShortPage = !blocked)
                                cancel(index, case, true, variant, afterShortPage = !blocked)
                                val stage = if (blocked) "full" else "short"
                                reports.getValue(variant).appendLine("# cancelled_$stage supersede=true revoke=true")
                            }
                        }
                        val grants = corpus.grants(index)
                        physicalRows += 96
                        for (case in grants) compare(index, case, number++, reps, reports)
                    }
                }
                if (selected != null) for ((arm, report) in reports) {
                    report.appendLine("# complete rows=$n")
                    val app = if (File("src/main").isDirectory) File(".") else File("app")
                    val dir = File(app, "build/reports/index")
                    check(dir.mkdirs() || dir.isDirectory)
                    val series = when {
                        deploy -> "search-deployment"
                        cross && arm == SearchPlanVariant.STRICT -> "search-strict-recheck"
                        else -> "search-${arm.tag}"
                    }
                    File(dir, "$series-$n.tsv").writeText(report.toString())
                }
            } finally {
                context.deleteDatabase(name)
            }
        }
    }

    private suspend fun measure(index: FileIndex, case: SearchPlanCase, attempt: SearchPlanAttempt): Long =
        withContext(searchAttempt.asContextElement(attempt)) {
            val start = System.nanoTime()
            val rows = case.read(index)
            val elapsed = System.nanoTime() - start
            check(elapsed > 0)
            check(rows == case.expected) { "Unexpected results in ${case.name}, route=${attempt.route}" }
            if (attempt.variant == SearchPlanVariant.RANKED) {
                check((attempt.countNs > 0) == attempt.explain) { "count must run once for the whole database" }
                if (attempt.observedRows != null) {
                    check(attempt.observedRows == physicalRows && attempt.blocked == blocked)
                }
                if (case.name == "absent") {
                    check(attempt.sequentialLiteral == "nosuchname941") { "Missing exact serial fallback" }
                }
                check(attempt.fullRead == (attempt.route == "full" || attempt.route == "retry")) {
                    "Incorrect fallback in ${case.name}, route=${attempt.route}"
                }
            }
            if (attempt.enabled && case.route != null) {
                val gated = blocked && (case.route == "recent" || case.route == "retry")
                if (gated) check(attempt.blocked && attempt.recentCount == 0)
                check(attempt.route == if (gated) "full" else case.route) {
                    "Unexpected plan in ${case.name}: ${attempt.route}, head=${attempt.headCount} recent=${attempt.recentCount}"
                }
                if (!gated) when (case.name) {
                    "late_tail" -> check(attempt.headCount == 4 && attempt.recentCount == 72)
                    "only_head" -> check(attempt.headCount == 4 && attempt.recentCount == 4)
                }
            }
            elapsed
        }

    private class PairSeries {
        val baseline = mutableListOf<Long>()
        val trial = mutableListOf<Long>()
        val routes = linkedMapOf<Boolean, String>()
        var short = 0
        var recent = 0
    }

    private suspend fun compare(
        index: FileIndex, case: SearchPlanCase, number: Int, reps: Int, reports: Map<SearchPlanVariant, StringBuilder>
    ) {
        index.setRoots(case.roots)
        val samples = variants.associateWith { PairSeries() }
        for (pair in (if (reps == 21) -2 else 0) until reps) {
            // ASAT, TASA, ATAS, SATA. A is a fresh production measurement for
            // each adjacent pair. Strict and stream each occupy all four slots.
            val order = if (cross && Math.floorMod(number + pair, 4) in 1..2) variants.asReversed() else variants
            for (arm in order) {
                val group = samples.getValue(arm)
                for (position in 0..1) {
                    val enabled = (number + pair + position) % 2 != 0
                    val attempt = SearchPlanAttempt(enabled, arm)
                    val elapsed = measure(index, case, attempt)
                    if (pair >= 0) (if (enabled) group.trial else group.baseline).add(elapsed)
                    check(group.routes.getOrPut(enabled) { attempt.route } == attempt.route)
                    group.short = attempt.headCount
                    if (enabled) group.recent = attempt.recentCount
                }
            }
        }
        for ((arm, group) in samples) with(group) {
            check(trial.size == reps && baseline.size == reps)
            reports.getValue(arm).appendLine(listOf(case.name, case.offset, case.expected.size, short, recent,
                routes.getValue(false), routes.getValue(true), if (number % 2 == 0) "base" else "trial",
                baseline.joinToString(","), trial.joinToString(",")).joinToString("\t"))
        }
    }

    // Pause before first fill or after detecting a short page. Neither barrier measures latency.
    private suspend fun cancel(
        index: FileIndex, case: SearchPlanCase, revoke: Boolean, arm: SearchPlanVariant,
        afterShortPage: Boolean = false
    ) = supervisorScope {
        val gate = SearchPlanGate(afterShortPage)
        val attempt = SearchPlanAttempt(true, arm, gate = gate)
        val worker = async(Dispatchers.IO) { measure(index, case, attempt) }
        try {
            check(gate.started.await(10, TimeUnit.SECONDS))
            if (revoke) index.setRoots(emptySet()) else worker.cancel()
            check(gate.signal?.isCanceled == true)
        } finally {
            gate.release.countDown()
        }
        check(runCatching { worker.await() }.exceptionOrNull() is CancellationException)
        if (afterShortPage) check(attempt.recentCount == 72 && !attempt.fullRead)
        if (revoke) {
            check(case.read(index).isEmpty())
            index.setRoots(case.roots)
        }
        measure(index, case, SearchPlanAttempt(true, arm))
    }
}
