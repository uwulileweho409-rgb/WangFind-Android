package com.wangfind.android.benchmark

import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wangfind.android.index.FileIndex
import com.wangfind.android.index.IndexDatabase
import com.wangfind.android.index.syntheticIndexEntry
import com.wangfind.android.storage.DirectoryBook
import com.wangfind.android.storage.Volume
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.ArrayDeque
import java.util.Locale
import java.util.UUID
import kotlin.math.ceil
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Explicit opt-in on a dedicated, unlocked device. No broad storage permission needed. */
@RunWith(AndroidJUnit4::class)
class RenderDeviceBenchmarkTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val options get() = InstrumentationRegistry.getArguments()
    private val target get() = context.packageName
    private val queries = linkedMapOf(
        "initials" to "bysj", "frequent" to "资料", "polyphone" to "cqyh",
        "latin" to "Document", "pinyin" to "biyesheji", "hanzi" to "概率"
    )

    @Test fun inputToPopulatedFrame() {
        assumeTrue("Enable with -e wfRender true", options.getString("wfRender") == "true")
        val sizes = (options.getString("wfSizes") ?: "10000,100000,500000")
            .split(',').map { it.trim().toInt() }.distinct()
        require(sizes.isNotEmpty() && sizes.all { it in setOf(512, 10_000, 100_000, 500_000) })
        for (n in sizes) {
            val repetitions = options.getString("wfRenderRepeats")?.toInt() ?: if (n == 512) 2 else 21
            require(repetitions in 1..100)
            benchmark(n, repetitions)
        }
    }

    private fun report(line: String) {
        instrumentation.sendStatus(2, Bundle().apply { putString("stream", "WF_RENDER $line\n") })
    }

    private fun benchmark(n: Int, repetitions: Int) {
        require(context.filesDir.usableSpace > n * 2304L + 384L * 1024 * 1024) {
            "Insufficient free space for the requested synthetic corpus"
        }
        val name = "render-${UUID.randomUUID()}.db"
        val file = context.getDatabasePath(name)
        val created = ArrayList<Path>()
        val index = FileIndex(context, name)
        val bookName = "checkpoints-$name"
        val book = DirectoryBook(context, bookName)
        val processBefore = Debug.getPss()
        try {
            val root = Files.createTempDirectory(context.filesDir.toPath(), "wf-render-").toRealPath()
            check(root.parent == context.filesDir.canonicalFile.toPath())
            created.add(root)
            val indexed = Files.createDirectory(root.resolve("Download")).also { created.add(it) }
            val live = Files.createDirectory(root.resolve("Live")).also { created.add(it) }
            repeat(128) { i ->
                val id = i.toString().padStart(6, '0')
                created.add(Files.createFile(live.resolve("Live_$id.txt")))
            }
            val volume = Volume(root.toFile(), "合成存储", "external_primary")
            val start = tick()
            runBlocking {
                index.setRoots(setOf(volume.root))
                val scan = index.begin(volume.root, true)
                for (i in 0 until n step 192) {
                    index.upsert(scan, List(minOf(n - i, 192)) { syntheticIndexEntry(volume.root, i + it) })
                }
                index.finishDirectory(scan, indexed.toString())
                index.finishDirectory(scan, volume.root)
                index.finish(scan, true)
                val dir = indexed.toFile()
                book.stage(volume.root, dir, dir.lastModified(), System.currentTimeMillis(), scan)
                book.commit(volume.root, scan)
                check(book.current(volume.root, dir, dir.lastModified()))
                assertEquals(n.toLong(), index.stats().count)
                index.maintenance()
            }
            val buildMs = (tick() - start) / 1_000_000
            val dbBytes = listOf("", "-wal", "-shm").sumOf { File(file.path + it).length() }
            val engine = IndexDatabase(context, name).use { helper ->
                val version = helper.readableDatabase.rawQuery("SELECT sqlite_version()", null).use {
                    check(it.moveToFirst())
                    it.getString(0)
                }
                "sqlite=$version fts4=${helper.fts}"
            }
            val stats = Statistics(n, repetitions)
            report("kind=fixture n=$n model=${Build.MODEL.replace(' ', '_')} sdk=${Build.VERSION.SDK_INT} " +
                "hardware=${Build.HARDWARE} $engine warmups=2 repeats=$repetitions page=72 " +
                "indexed_rows=$n live_rows=128 index_stats_ms=$buildMs db_bytes=$dbBytes " +
                "pre_fixture_pss_kib=$processBefore")
            ActivityScenario.launch(ComponentActivity::class.java).use { activity ->
                lateinit var harness: RenderHarness
                activity.onActivity { owner ->
                    owner.enableEdgeToEdge()
                    harness = RenderHarness(owner, index, volume, book)
                    owner.setContent { harness.Content() }
                }
                val automation = instrumentation.uiAutomation
                checkNotNull(automation) { "UiAutomation unavailable" }
                editable().release()
                activity.onActivity {
                    val view = it.window.decorView
                    check(it.hasWindowFocus())
                    report("kind=window n=$n width=${view.width} height=${view.height} " +
                        "hardware_accel=${view.isHardwareAccelerated} refresh_hz=${view.display?.refreshRate}")
                }
                for (iteration in -2 until repetitions) {
                    for ((key, query) in queries) {
                        val sample = RenderSample(key, query)
                        val field = editable()
                        try {
                            val args = Bundle().apply {
                                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, query)
                            }
                            harness.arm(sample)
                            sample.started = tick()
                            check(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                                "Compose editor rejected text in $key"
                            }
                        } finally {
                            field.release()
                        }
                        observe(sample, iteration, stats)
                    }
                    if (iteration >= 0) stats.memory("search")
                }
                for (iteration in -2 until repetitions) {
                    for ((case, folder) in listOf("indexed" to indexed, "live" to live)) {
                        val sample = RenderSample(case, folder = folder.toFile(), live = folder == live)
                        activity.onActivity { harness.folder(sample) }
                        observe(sample, iteration, stats)
                    }
                    if (iteration >= 0) stats.memory("directories")
                }
            }
            stats.summary()
        } finally {
            try {
                try {
                    index.close()
                    context.deleteDatabase(name)
                } finally {
                    book.close()
                    context.deleteDatabase(bookName)
                }
            } finally {
                // Remove only nodes created by this test. Unknown children prevent directory deletion.
                for (path in created.asReversed()) Files.deleteIfExists(path)
            }
        }
    }

    private fun observe(sample: RenderSample, iteration: Int, stats: Statistics) {
        val phases = sample.awaitMetrics()
        // This assertion is outside the timers. An empty, loading or stale page is not a sample.
        val expected = sample.firstStem
        findNode { node ->
            node.text?.contains(expected) == true || node.contentDescription?.contains(expected) == true
        }.release()
        if (iteration >= 0) stats.record(sample.case, sample.rows, phases)
    }

    private fun editable() = findNode { node ->
        node.isEditable && node.isEnabled &&
            node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }
    }

    @Suppress("DEPRECATION")
    private fun AccessibilityNodeInfo.release() {
        if (Build.VERSION.SDK_INT < 33) recycle()
    }

    private fun findNode(match: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
        val end = SystemClock.elapsedRealtime() + 10_000
        val automation = checkNotNull(instrumentation.uiAutomation)
        val packageName = target
        while (SystemClock.elapsedRealtime() < end) {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            automation.rootInActiveWindow?.let { queue.add(it) }
            try {
                var visited = 0
                while (queue.isNotEmpty() && visited++ < 512) {
                    val node = queue.removeFirst()
                    var keep = false
                    try {
                        if (node.packageName?.toString() != packageName) continue
                        if (node.isVisibleToUser && match(node)) {
                            keep = true
                            return node
                        }
                        for (i in 0 until node.childCount) node.getChild(i)?.let { queue.add(it) }
                    } finally {
                        if (!keep) node.release()
                    }
                }
            } finally {
                queue.forEach { it.release() }
            }
            SystemClock.sleep(16)
        }
        error("Expected an accessible editor or first result in the synthetic test Activity")
    }

    private inner class Statistics(private val count: Int, private val repetitions: Int) {
        private val durations = linkedMapOf<String, MutableMap<String, MutableList<Long>>>()
        private val rows = mutableMapOf<String, Int>()
        private val memory = linkedMapOf<String, MutableMap<String, MutableList<Long>>>()

        fun record(case: String, visible: Int, phases: Map<String, Long>) {
            val before = rows.put(case, visible)
            check(before == null || before == visible)
            val records = durations.getOrPut(case) { linkedMapOf() }
            phases.forEach { (key, value) -> records.getOrPut(key) { mutableListOf() }.add(value) }
        }

        fun memory(phase: String) {
            instrumentation.waitForIdleSync()
            val runtime = Runtime.getRuntime()
            val metrics = mapOf(
                "pss" to Debug.getPss(),
                "heap" to (runtime.totalMemory() - runtime.freeMemory()) / 1024,
                "native" to Debug.getNativeHeapAllocatedSize() / 1024
            )
            val records = memory.getOrPut(phase) { linkedMapOf() }
            metrics.forEach { (key, value) -> records.getOrPut(key) { mutableListOf() }.add(value) }
        }

        private fun percentile(values: List<Long>, p: Double): Long {
            check(values.size == repetitions)
            return values.sorted()[ceil(values.size * p).toInt() - 1]
        }

        private fun ms(ns: Long) = String.format(Locale.ROOT, "%.3f", ns / 1e6)

        fun summary() {
            check(durations.keys == queries.keys + setOf("indexed", "live"))
            for ((case, values) in durations) {
                val times = values.entries.joinToString(" ") { (key, samples) ->
                    "${key}_p50_ms=${ms(percentile(samples, 0.50))} " +
                        "${key}_p95_ms=${ms(percentile(samples, 0.95))}"
                }
                // Transport synthetic timings only. Preserve per-iteration associations for attribution.
                for ((key, samples) in values) {
                    report("kind=series n=$count case=$case metric=$key ns=${samples.joinToString(",")}")
                }
                val frame = if ("commit" in values) "hardware_commit" else "draw_only"
                report("kind=latency n=$count case=$case frame=$frame samples=$repetitions " +
                    "rows=${rows[case]} $times")
            }
            for ((phase, values) in memory) {
                val sizes = values.entries.joinToString(" ") { (key, samples) ->
                    "${key}_p50_kib=${percentile(samples, 0.50)} " +
                        "${key}_p95_kib=${percentile(samples, 0.95)} " +
                        "${key}_max_kib=${samples.maxOrNull()}"
                }
                report("kind=memory n=$count phase=$phase samples=$repetitions $sizes")
            }
        }
    }
}
