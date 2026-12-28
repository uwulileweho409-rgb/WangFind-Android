package com.wangfind.android.index

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.index.IndexStressCorpus.Pass
import com.wangfind.android.index.IndexStressCorpus.Probe
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/**
 * Separate from the normal distribution benchmark. All n rows have the same leaf name.
 * WF_INDEX_STRESS=10000,100000,500000 enables independent, timed private databases.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class IndexStressProfileTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test fun duplicateNamesColdPagesAndCancellation() = runBlocking<Unit> {
        val enabled = System.getenv("WF_INDEX_STRESS")?.takeIf { it.isNotBlank() }
        val sizes = enabled?.split(',')?.map { it.trim().toInt() } ?: listOf(768)
        check(enabled == null || sizes.all { it in setOf(10_000, 100_000, 500_000) })
        for (n in sizes.distinct()) {
            val db = "wf-stress-${UUID.randomUUID()}.db"
            val path = context.getDatabasePath(db).canonicalFile
            check(!path.exists())
            try {
                IndexStressMetrics(n, enabled != null).use { metrics ->
                    Trial(context, db, path, IndexStressCorpus(n), metrics).run()
                }
            } finally {
                context.deleteDatabase(db)
            }
        }
    }

    private class Trial(
        private val context: Context,
        private val db: String,
        private val file: File,
        private val corpus: IndexStressCorpus,
        private val report: IndexStressMetrics
    ) {
        private val n = corpus.n
        private val repeated = if (n < 10_000) 2 else 21
        private val volumes = setOf(corpus.root)

        suspend fun run() {
            runtimeFeatures()
            report.line("group\tcase\tn\tp50_ms\tp95_ms\tmax_ms\tdetails\traw_ns")
            FileIndex(context, db).use { index ->
                index.setRoots(volumes)
                write(index, Pass.INSERT)
                write(index, Pass.RECHECK)
                write(index, Pass.EDIT)
                check(index.stats().count == n.toLong())
                check(index.isReady(corpus.root))
                val middle = corpus.row(n / 2, Pass.EDIT)
                val row = checkNotNull(index.get(middle.path))
                check(row.id == n / 2 + 1L && row.modified == middle.modified && row.eventTime == middle.added)
                index.maintenance()
                for (probe in corpus.terms) warm(index, probe)
                report.memory("same_names_warm")
                if (n >= 10_000) {
                    IndexStressCancellation.measure(index, corpus, report, revoke = false)
                    IndexStressCancellation.measure(index, corpus, report, revoke = true)
                    report.memory("same_names_cancel")
                }
            }
            inspect()
            for (probe in corpus.terms.filter { it.cold }) reopen(probe)
            report.memory("same_names_reopened")
            FileIndex(context, db).use { index ->
                index.setRoots(volumes)
                write(index, Pass.FLAT)
                check(index.stats().count == n.toLong() + corpus.flatCount)
                index.maintenance()
                report.line("# directory synthetic_siblings=${corpus.flatCount} total_rows=${n + corpus.flatCount}")
                for (probe in corpus.directory) warm(index, probe)
            }
            report.memory("with_flat_directory")
            report.line("# complete rows=$n")
        }

        private suspend fun write(index: FileIndex, pass: Pass) {
            val count = if (pass == Pass.FLAT) corpus.flatCount else n
            val elapsed = ArrayList<Long>()
            val quarters = List(4) { ArrayList<Long>() }
            val start = System.nanoTime()
            val scan = index.begin(corpus.root, full = pass == Pass.INSERT)
            for (i in 0 until count step 192) {
                val rows = List(minOf(192, count - i)) { corpus.row(i + it, pass) }
                val before = System.nanoTime()
                index.upsert(scan, rows)
                val duration = System.nanoTime() - before
                elapsed.add(duration)
                if (rows.size == 192) quarters[i * 4 / count].add(duration)
            }
            if (pass == Pass.FLAT) index.finishDirectory(scan, corpus.flat)
            index.finish(scan, true)
            val total = System.nanoTime() - start
            val label = pass.name.lowercase()
            report.line("# write pass=$label rows=$count total_ns=$total upsert_ns=${elapsed.sum()} " +
                "main_bytes=${file.length()} wal_bytes=${File(file.path + "-wal").length()}")
            report.samples("upsert", label, elapsed, "batch=192", raw = false)
            for ((quarter, values) in quarters.withIndex()) {
                if (values.isNotEmpty()) report.samples("upsert_q${quarter + 1}", label, values, raw = false)
            }
            report.memory(label)
        }

        private suspend fun warm(index: FileIndex, probe: Probe) {
            repeat(2) { corpus.checkPage(index, probe) }
            val durations = List(repeated) { corpus.checkPage(index, probe) }
            report.samples("warm", probe.label, durations,
                "rows=${probe.ids.size} offset=${probe.offset} sort=${probe.sort}")
        }

        private suspend fun reopen(probe: Probe) {
            val reopen = ArrayList<Long>()
            val cold = ArrayList<Long>()
            val verified = ArrayList<Long>()
            val after = ArrayList<Long>()
            var pages = 0L
            repeat(repeated) {
                // Fresh connection with ordinary host page cache.
                reopen.add(once(probe))
                if (report.cold) {
                    val state = report.inspect(file, "cold").split(' ').map { it.toLong() }
                    check(state.size == 3 && state[0] > 0 && state.drop(1).all { it in 0..state[0] })
                    pages = state[0]
                    after.add(state[2])
                    val elapsed = once(probe)
                    cold.add(elapsed)
                    if (state[2] == 0L) verified.add(elapsed)
                }
            }
            report.samples("reopen", probe.label, reopen, "connection_only")
            if (report.cold) {
                val label = if (verified.size == repeated) "cold_pages" else "cache_hint"
                report.samples(label, probe.label, cold, "verified_zero=${verified.size} pages=$pages " +
                    "residual_pages=${after.joinToString(",")}")
            }
        }

        private suspend fun once(probe: Probe): Long {
            val start = System.nanoTime()
            return FileIndex(context, db).use { index ->
                index.setRoots(volumes)
                val setup = System.nanoTime() - start
                setup + corpus.checkPage(index, probe)
            }
        }

        private fun inspect() {
            IndexDatabase(context, db).use { helper ->
                val details = StringBuilder()
                IndexFootprint.append(helper, n, details)
                report.line(details.toString().trimEnd())
                helper.writableDatabase.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use {
                    check(it.moveToFirst() && it.getInt(0) == 0)
                }
            }
            val size = listOf("", "-wal", "-shm").sumOf { File(file.path + it).length() }
            report.line("# closed_database_bytes=$size average_bytes_per_row=${size.toDouble() / n}")
            if (report.linux) report.line(report.inspect(file, "profile"))
        }

        private fun runtimeFeatures() {
            SQLiteDatabase.create(null).use { temp ->
                val version = temp.rawQuery("SELECT sqlite_version()", null).use {
                    check(it.moveToFirst())
                    it.getString(0)
                }
                val features = try {
                    temp.execSQL("CREATE VIRTUAL TABLE words USING fts5(body)")
                    temp.execSQL("INSERT INTO words VALUES('毕业设计 bysj')")
                    fun matches(query: String): Int = temp.rawQuery(
                        "SELECT COUNT(*) FROM words WHERE words MATCH ?", arrayOf(query)
                    ).use {
                        check(it.moveToFirst())
                        it.getInt(0)
                    }
                    check(matches("毕业设计") == 1 && matches("bysj") == 1 && matches("不存在") == 0)
                    "fts5=true one=${matches("业")} two=${matches("业设")}"
                } catch (error: SQLiteException) {
                    if (!error.message.orEmpty().contains("no such module: fts5", true)) throw error
                    "fts5=false"
                }
                report.line("# sqlite=$version $features")
            }
        }
    }
}
