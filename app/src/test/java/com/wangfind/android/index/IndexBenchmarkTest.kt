package com.wangfind.android.index

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Sort
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlin.math.ceil
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/**
 * Host-side Android API 31 native SQLite, actual FileIndex code path.
 * WF_INDEX_BENCHMARK=10000,100000,500000 enables large generated corpora.
 * Default CI runs a 512-row correctness pass to keep the benchmark executable.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class IndexBenchmarkTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val volume = "/wf-synthetic"
    private val folder = "$volume/Download"
    private val cases = listOf(
        "概", "概率", "毕业设计", "biyesheji", "bysj", "cqyh", "ocument",
        "微信 zip", "size:>100MB", "ext:pdf", "~毕计", "资料", "NoSuchName941"
    )

    @Test fun benchmark() = runBlocking {
        val sizes = System.getenv("WF_INDEX_BENCHMARK")?.takeIf { it.isNotBlank() }
            ?.split(',')?.map { it.trim().toInt() } ?: listOf(512)
        for (n in sizes) {
            require(n in 512..500_000)
            measure(n)
        }
    }

    private fun synthetic(i: Int): Entry {
        val n = i.toString().padStart(6, '0')
        val name = when (i % 128) {
            0 -> "毕业设计_$n.pdf"
            1 -> "概率论与数理统计_$n.pdf"
            2 -> "重庆银行_$n.zip"
            3 -> "Document_$n.docx"
            else -> "资料_$n." + listOf("pdf", "jpg", "txt", "mp4")[i % 4]
        }
        val ext = name.substringAfterLast('.')
        val kind = when (ext) {
            "jpg" -> "图片"
            "mp4" -> "视频"
            "zip" -> "压缩包"
            else -> "文档"
        }
        return Entry(
            path = "$folder/$name", name = name, root = volume, ext = ext,
            kind = kind, mime = "application/octet-stream", identity = "v:$i",
            size = if (i % 9 == 0) 150L * 1024 * 1024 else 1024L * i % 104857600L,
            modified = 1_700_000_000_000L + i * 1000L,
            source = if (ext == "zip") "微信" else "下载"
        )
    }

    private fun percentile(samples: List<Long>, p: Double): String {
        val sorted = samples.sorted()
        val nanos = sorted[ceil(sorted.size * p).toInt() - 1]
        return String.format(Locale.ROOT, "%.3f", nanos / 1e6)
    }

    private fun procKiB(key: String): Long = runCatching {
        File("/proc/self/status").useLines { lines ->
            lines.first { it.startsWith("$key:") }.substringAfter(':').trim()
                .substringBefore(' ').toLong()
        }
    }.getOrDefault(-1)

    private suspend fun measure(n: Int) {
        val dbName = "bench-${UUID.randomUUID()}.db"
        val base = context.getDatabasePath(dbName)
        val rt = Runtime.getRuntime()
        val repeats = if (n == 512) 2 else 21
        val report = StringBuilder()
        val output = if (File("src/main").isDirectory) File("build/reports/index")
            else File("app/build/reports/index")
        var peakHeap = 0L
        fun sampleMemory() {
            peakHeap = maxOf(peakHeap, rt.totalMemory() - rt.freeMemory())
        }
        var index = FileIndex(context, dbName)
        try {
            index.setRoots(setOf(volume))
            val t0 = System.nanoTime()
            val scan = index.begin(volume, full = true)
            for (start in 0 until n step 192) {
                index.upsert(scan, List(minOf(192, n - start)) { synthetic(start + it) })
                sampleMemory()
            }
            index.finishDirectory(scan, folder)
            index.finishDirectory(scan, volume)
            index.finish(scan, true)
            val buildMs = (System.nanoTime() - t0) / 1_000_000
            assertEquals(n.toLong(), index.stats().count)
            index.maintenance()
            index.close()
            val sqlite = IndexDatabase(context, dbName).use { helper ->
                val db = helper.readableDatabase
                val version = db.rawQuery("SELECT sqlite_version()", null).use {
                    check(it.moveToFirst())
                    it.getString(0)
                }
                "sqlite=$version fts4=${helper.fts}"
            }
            val onDisk = listOf("", "-wal", "-shm").sumOf { suffix ->
                File(base.path + suffix).length()
            }
            report.appendLine("# Host Robolectric native SQLite API 31, no UI or keyboard time")
            report.appendLine("# n=$n batch=192 page=60 sort=NEWEST repeat=$repeats $sqlite")
            report.appendLine("# os=${System.getProperty("os.name")} ${System.getProperty("os.arch")} " +
                "jdk=${System.getProperty("java.version")} cores=${rt.availableProcessors()}")
            report.appendLine("# index_ms=$buildMs database_bytes=$onDisk")
            report.appendLine("query\trows\tfirst_after_reopen_ms\twarm_p50_ms\twarm_p95_ms")
            val mixed = ArrayList<Long>()
            val names = ArrayList<Long>()
            for (q in cases) {
                index = FileIndex(context, dbName)
                index.setRoots(setOf(volume))
                val firstStart = System.nanoTime()
                val expected = index.search(q, Sort.NEWEST, 60)
                val first = System.nanoTime() - firstStart
                if (q == "NoSuchName941") assertTrue(expected.isEmpty()) else assertTrue(q, expected.isNotEmpty())
                if (q in setOf("bysj", "biyesheji", "毕业设计", "~毕计")) {
                    assertTrue(expected.all { "毕业设计" in it.name })
                }
                if (q == "微信 zip") assertTrue(expected.all { it.source == "微信" && it.ext == "zip" })
                if (q == "size:>100MB") assertTrue(expected.all { it.size > 104857600L })
                if (q == "ext:pdf") assertTrue(expected.all { it.ext == "pdf" })
                val samples = ArrayList<Long>()
                repeat(repeats + 2) { pass ->
                    val before = System.nanoTime()
                    val page = index.search(q, Sort.NEWEST, 60)
                    val elapsed = System.nanoTime() - before
                    assertEquals(expected, page)
                    if (pass >= 2) samples.add(elapsed)
                }
                mixed.addAll(samples)
                if (q !in setOf("微信 zip", "size:>100MB", "ext:pdf", "~毕计")) names.addAll(samples)
                report.appendLine(
                    "$q\t${expected.size}\t${percentile(listOf(first), 1.0)}" +
                        "\t${percentile(samples, 0.5)}\t${percentile(samples, 0.95)}"
                )
                sampleMemory()
                index.close()
            }
            report.appendLine("# names_p50_ms=${percentile(names, 0.5)} names_p95_ms=${percentile(names, 0.95)}")
            report.appendLine("# all_p50_ms=${percentile(mixed, 0.5)} all_p95_ms=${percentile(mixed, 0.95)}")
            report.appendLine("# sampled_heap_peak_bytes=$peakHeap rss_kib=${procKiB("VmRSS")} " +
                "process_peak_rss_kib=${procKiB("VmHWM")}")
            if (System.getenv("WF_INDEX_PROFILE") != "0") {
                IndexDatabase(context, dbName).use { helper -> IndexFootprint.append(helper, n, report) }
            }
            if (n > 512) {
                check(mixed.all { it > 0 }) { "The host monotonic clock did not advance." }
                output.mkdirs()
                File(output, "native-$n.tsv").writeText(report.toString())
                println(report)
            }
        } finally {
            index.close()
            context.deleteDatabase(dbName)
        }
    }
}
