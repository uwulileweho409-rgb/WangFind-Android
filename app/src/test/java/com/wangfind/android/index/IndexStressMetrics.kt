package com.wangfind.android.index

import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Sampling stays outside timed DB calls. VmHWM is the OS high-water mark of the entire JVM. */
internal class IndexStressMetrics(
    private val n: Int, private val full: Boolean, private val series: String = "stress"
) : AutoCloseable {
    private val runtime = Runtime.getRuntime()
    private val output = StringBuilder()
    private val heap = AtomicLong()
    private val rss = AtomicLong()
    private val watcher = if (full) Executors.newSingleThreadScheduledExecutor { work ->
        Thread(work, "wf-stress-memory").apply { isDaemon = true }
    } else null
    private val app = if (File("src/main").isDirectory) File(".") else File("app")
    private val helper = File(app.parentFile ?: app, "tools/inspect_stress_db.py").let {
        if (it.isFile) it else File(app, "../tools/inspect_stress_db.py")
    }
    val linux = full && System.getProperty("os.name") == "Linux"
    val cold = linux && System.getenv("WF_INDEX_COLD") != "0"

    init {
        require(series == "stress" || series == "maintenance")
        line("# android_api=31 engine=Robolectric_native rows=$n batch=192 page=60 " +
            "os=${System.getProperty("os.name")} arch=${System.getProperty("os.arch")} " +
            "java=${System.getProperty("java.version")} cores=${runtime.availableProcessors()}")
        sample()
        watcher?.scheduleWithFixedDelay(::sample, 80, 80, TimeUnit.MILLISECONDS)
    }

    private fun kib(field: String) = runCatching {
        File("/proc/self/status").useLines { lines ->
            lines.first { it.startsWith("$field:") }.substringAfter(':').trim().substringBefore(' ').toLong()
        }
    }.getOrDefault(-1L)

    private fun sample() {
        heap.accumulateAndGet(runtime.totalMemory() - runtime.freeMemory()) { a, b -> maxOf(a, b) }
        rss.accumulateAndGet(kib("VmRSS")) { a, b -> maxOf(a, b) }
    }

    fun memory(phase: String) {
        sample()
        line("# memory phase=$phase heap_peak_bytes=${heap.get()} sampled_peak_rss_kib=${rss.get()} " +
            "rss_kib=${kib("VmRSS")} process_hwm_kib=${kib("VmHWM")}")
    }

    fun line(value: String) {
        output.appendLine(value)
    }

    fun samples(group: String, label: String, values: List<Long>, details: String = "", raw: Boolean = true) {
        check(values.isNotEmpty() && values.all { it >= 0 })
        val sorted = values.sorted()
        fun ms(percent: Int): String {
            val ns = sorted[(sorted.size * percent + 99) / 100 - 1]
            return String.format(Locale.ROOT, "%.3f", ns / 1e6)
        }
        val tail = if (raw) values.joinToString(",") else "-"
        line("$group\t$label\t${sorted.size}\t${ms(50)}\t${ms(95)}\t${ms(100)}\t$details\t$tail")
    }

    /** Run only with the canonical name of this test's closed UUID database. */
    fun inspect(db: File, action: String): String {
        require(linux && action in listOf("profile", "cold") && helper.isFile)
        val proc = ProcessBuilder("python3", helper.canonicalPath, action, db.canonicalPath, n.toString())
            .redirectErrorStream(true).start()
        try {
            check(proc.waitFor(120, TimeUnit.SECONDS)) { "Fixture inspection timeout" }
            val text = proc.inputStream.bufferedReader().use { it.readText() }.trim()
            check(proc.exitValue() == 0) { "Fixture inspection failed ($action): " + text.lineSequence().last() }
            return text
        } finally {
            if (proc.isAlive) proc.destroyForcibly()
        }
    }

    override fun close() {
        watcher?.shutdownNow()
        if (full) {
            val target = File(app, "build/reports/index")
            check(target.mkdirs() || target.isDirectory)
            File(target, "$series-$n.tsv").writeText(output.toString())
        }
    }
}
