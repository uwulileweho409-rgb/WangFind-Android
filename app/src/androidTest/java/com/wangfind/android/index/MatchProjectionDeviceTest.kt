package com.wangfind.android.index

import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wangfind.android.model.Entry
import com.wangfind.android.model.MatchHints
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

/** Isolate the production page projection from SQLite, Compose and main-thread queueing. */
@RunWith(AndroidJUnit4::class)
class MatchProjectionDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val root = "/wf-synthetic"
    private val page = 72
    private val repeats = 21

    private fun report(line: String) {
        instrumentation.sendStatus(2, Bundle().apply { putString("stream", "WF_HINT $line\n") })
    }

    private data class Scenario(
        val code: String, val query: String, val residue: Int, val expected: MatchHints
    )

    private fun samples(residue: Int): List<Entry> = List(page) { i ->
        syntheticIndexEntry(root, (3905 - i) * 128 + residue)
    }

    private fun ms(ns: Long) = String.format(Locale.ROOT, "%.3f", ns / 1_000_000.0)

    @Test fun projectAnAlreadyFetchedPage() = runBlocking<Unit> {
        val context = instrumentation.targetContext
        val database = "wf-hint-${UUID.randomUUID()}.db"
        val base = root.length + 1
        val cases = listOf(
            Scenario("latin", "Document", 3, MatchHints(listOf(0..7))),
            Scenario("initials", "bysj", 0, MatchHints(listOf(0..3), reason = "拼音首字母")),
            Scenario("frequent", "资料", 4, MatchHints(listOf(0..1))),
            Scenario("polyphone", "cqyh", 2, MatchHints(listOf(0..3), reason = "拼音首字母")),
            Scenario("pinyin", "biyesheji", 0, MatchHints(listOf(0..3), reason = "拼音")),
            Scenario("hanzi", "概率", 1, MatchHints(listOf(0..1))),
            Scenario("fuzzy", "~毕计", 0, MatchHints(listOf(0..0, 3..3), reason = "模糊匹配")),
            Scenario("path", "path:Download", 3,
                MatchHints(pathRanges = listOf(base until base + 8), reason = "路径"))
        )
        report("sdk=${Build.VERSION.SDK_INT} model=${Build.MODEL.replace(' ', '_')} " +
            "hardware=${Build.HARDWARE} page=$page repeats=$repeats warmups=2 pss_kib=${Debug.getPss()}")
        try {
            FileIndex(context, database).use { index ->
                index.setRoots(setOf(root))
                withContext(Dispatchers.IO) {
                    for (example in cases) {
                        val rows = samples(example.residue)
                        val exact = rows.associate { it.path to example.expected }
                        val wall = ArrayList<Long>()
                        val cpu = ArrayList<Long>()
                        var first = 0L
                        for (i in -2 until repeats) {
                            val thread = Thread.currentThread()
                            val cpuBefore = Debug.threadCpuTimeNanos()
                            val start = SystemClock.elapsedRealtimeNanos()
                            val hints = index.matchHints(example.query, rows)
                            val elapsed = SystemClock.elapsedRealtimeNanos() - start
                            val cpuTime = Debug.threadCpuTimeNanos() - cpuBefore
                            if (i == -2) first = elapsed
                            if (i >= 0) {
                                wall.add(elapsed)
                                if (thread === Thread.currentThread() && cpuTime > 0L) cpu.add(cpuTime)
                            }
                            // Validate every path and every reason after the measured interval.
                            assertEquals(example.code, exact, hints)
                        }
                        val t = wall.sorted()
                        val cpuReport = if (cpu.size == repeats) {
                            val sorted = cpu.sorted()
                            "cpu_p50_ms=${ms(sorted[10])} cpu_p95_ms=${ms(sorted[19])}"
                        } else "cpu_valid=${cpu.size}"
                        report("case=${example.code} first_ms=${ms(first)} p50_ms=${ms(t[10])} " +
                            "p95_ms=${ms(t[19])} max_ms=${ms(t.last())} $cpuReport " +
                            "pss_kib=${Debug.getPss()} raw_ns=${wall.joinToString(",")}")
                    }
                }
                index.setRoots(emptySet())
                check(index.matchHints("bysj", samples(0)).isEmpty())
            }
            assertFalse(context.getDatabasePath(database).exists())
        } finally {
            context.deleteDatabase(database)
        }
    }
}
