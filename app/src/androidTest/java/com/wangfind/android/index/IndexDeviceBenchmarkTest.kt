package com.wangfind.android.index

import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.wangfind.android.model.Sort
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlin.math.ceil
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Run on a dedicated test device with -e wfSizes 10000,100000,500000. */
class IndexDeviceBenchmarkTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val root = "/wf-synthetic"

    @Test fun syntheticFirstPage() = runBlocking {
        val raw = InstrumentationRegistry.getArguments().getString("wfSizes") ?: "512"
        for (n in raw.split(',').map { it.trim().toInt() }) {
            require(n in 512..500_000)
            benchmark(n)
        }
    }

    private fun now(): Long = SystemClock.elapsedRealtimeNanos()

    private fun percentile(times: List<Long>, p: Double): String {
        val n = times.sorted()[ceil(times.size * p).toInt() - 1]
        return String.format(Locale.ROOT, "%.3f", n / 1e6)
    }

    private fun report(line: String) {
        instrumentation.sendStatus(2, Bundle().apply { putString("stream", "WF_INDEX $line\n") })
    }

    private suspend fun benchmark(n: Int) {
        val name = "device-bench-${UUID.randomUUID()}.db"
        val file = context.getDatabasePath(name)
        // Leave storage pressure headroom. Only a synthetic temporary DB is touched.
        val available = context.filesDir.usableSpace
        require(available > n * 2048L + 128L * 1024 * 1024) { "测试设备可用空间不足" }
        val repeatCount = if (n == 512) 2 else 21
        var index = FileIndex(context, name)
        var peakPss = Debug.getPss()
        try {
            index.setRoots(setOf(root))
            val t0 = now()
            val scan = index.begin(root, true)
            for (start in 0 until n step 192) {
                index.upsert(scan, List(minOf(n - start, 192)) { syntheticIndexEntry(root, start + it) })
                if (start % (192 * 100) == 0) peakPss = maxOf(peakPss, Debug.getPss())
            }
            index.finishDirectory(scan, "$root/Download")
            index.finishDirectory(scan, root)
            index.finish(scan, true)
            val indexMs = (now() - t0) / 1_000_000
            assertEquals(n.toLong(), index.stats().count)
            index.maintenance()
            index.close()
            val bytes = listOf("", "-wal", "-shm").sumOf { File(file.path + it).length() }
            val capabilities = IndexDatabase(context, name).use { helper ->
                val sqlite = helper.readableDatabase.rawQuery("SELECT sqlite_version()", null).use {
                    check(it.moveToFirst())
                    it.getString(0)
                }
                "sqlite=$sqlite fts4=${helper.fts}"
            }
            report("model=${Build.MODEL} sdk=${Build.VERSION.SDK_INT} $capabilities n=$n " +
                "index_ms=$indexMs database_bytes=$bytes page=60 repeats=$repeatCount")
            val names = ArrayList<Long>()
            for (q in listOf(
                    "概", "概率", "毕业设计", "biyesheji", "bysj", "cqyh", "ocument",
                    "微信 zip", "size:>100MB", "ext:pdf", "~毕计", "资料", "NoSuchName941"
                )
            ) {
                index = FileIndex(context, name)
                index.setRoots(setOf(root))
                val start = now()
                val first = index.search(q, Sort.NEWEST, 60)
                val initial = now() - start
                assertTrue(if (q == "NoSuchName941") first.isEmpty() else first.isNotEmpty())
                val times = ArrayList<Long>()
                repeat(repeatCount + 2) { pass ->
                    val before = now()
                    val page = index.search(q, Sort.NEWEST, 60)
                    val elapsed = now() - before
                    assertEquals(first, page)
                    if (pass >= 2) times.add(elapsed)
                }
                if (q !in setOf("微信 zip", "size:>100MB", "ext:pdf", "~毕计")) names.addAll(times)
                peakPss = maxOf(peakPss, Debug.getPss())
                report("query=$q rows=${first.size} reopened_ms=${percentile(listOf(initial), 1.0)} " +
                    "p50_ms=${percentile(times, 0.5)} p95_ms=${percentile(times, 0.95)}")
                index.close()
            }
            report("n=$n names_p50_ms=${percentile(names, 0.5)} names_p95_ms=${percentile(names, 0.95)} " +
                "sampled_peak_pss_kib=$peakPss")
        } finally {
            index.close()
            context.deleteDatabase(name)
        }
    }
}
