package com.wangfind.android.index

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Sort
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Paired SQL-only measurements. No activity, scanner, app index, user document or storage grant. */
@RunWith(AndroidJUnit4::class)
class SearchPlanDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val runId = UUID.randomUUID()
    // Match the approximate width of the render harness's app-private fixture
    // (files/wf-render- plus 19 digits). This string exists only in the index.
    private val root = "/mock/user/0/com.wangfind.android/files/wf-render-" + "0".repeat(19)
    private val cases = listOf(
        Probe("initials", "bysj", 0), Probe("frequent", "资料", 4), Probe("polyphone", "cqyh", 2),
        Probe("latin", "Document", 3), Probe("pinyin", "biyesheji", 0), Probe("hanzi", "概率", 1)
    )

    @Test fun compareWarmReadPaths() {
        val options = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit -e wfSearchPlan true required", options.getString("wfSearchPlan") == "true")
        check(Build.VERSION.SDK_INT == 31) { "API 31 required for this comparison" }
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && Build.PRODUCT.contains("sdk") &&
            Build.SUPPORTED_ABIS.contains("x86_64"))
        val property = checkNotNull(instrumentation.uiAutomation).executeShellCommand("getprop ro.kernel.qemu")
        val qemu = ParcelFileDescriptor.AutoCloseInputStream(property).bufferedReader().use { it.readLine()?.trim() }
        check(qemu == "1") { "Dedicated QEMU device required" }
        val sizes = when (options.getString("wfSizes")) {
            "16384" -> listOf(16_384)
            "100000,500000" -> listOf(100_000, 500_000)
            else -> error("Explicit smoke or complete paired benchmark sizes required")
        }
        runBlocking(Dispatchers.IO) {
            for (n in sizes) experiment(instrumentation.targetContext.applicationContext, n)
        }
    }

    private fun report(text: String) {
        instrumentation.sendStatus(2, Bundle().apply { putString("stream", "WF_SEARCH_PLAN run=$runId $text\n") })
    }

    private suspend fun experiment(app: Context, n: Int) {
        val name = "wf-plan-${UUID.randomUUID()}.db"
        val file = app.getDatabasePath(name)
        check(file.canonicalFile.parentFile == File(app.dataDir, "databases").canonicalFile)
        val files = listOf("", "-wal", "-shm", "-journal").map { File(file.path + it).toPath() }
        check(files.all { Files.notExists(it, LinkOption.NOFOLLOW_LINKS) })
        check(app.filesDir.usableSpace > n * 2304L + 384L * 1024 * 1024)
        val repeats = if (n == 16_384) 2 else 21
        try {
            val (expected, bytes) = FileIndex(app, name).use { index ->
                index.setRoots(setOf(root))
                val scan = index.begin(root, true)
                for (start in 0 until n step 192) {
                    index.upsert(scan, List(minOf(192, n - start)) { syntheticIndexEntry(root, start + it) })
                }
                index.finishDirectory(scan, "$root/Download")
                index.finishDirectory(scan, root)
                index.finish(scan, true)
                check(index.stats().count == n.toLong())
                index.maintenance()
                val size = files.sumOf { it.toFile().length() }
                cases.associateWith { probe ->
                    val page = index.search(probe.text, Sort.NEWEST, 73)
                    val ids = (n - 1 downTo 0).asSequence().filter {
                        if (probe.residue == 4) it % 128 >= 4 else it % 128 == probe.residue
                    }.take(73).map { it + 1L }.toList()
                    check(page.size == 73 && page.map(Entry::id) == ids)
                    page
                } to size
            }
            IndexDatabase(app, name).use { helper ->
                val db = helper.writableDatabase
                check(helper.fts) { "FTS4 required for this comparison" }
                val meta = "SELECT sqlite_version(),length(CAST(root AS BLOB)) FROM files LIMIT 1"
                val (version, rootBytes) = db.rawQuery(meta, null).use {
                    check(it.moveToFirst())
                    it.getString(0) to it.getInt(1)
                }
                check(bytes > 0L && rootBytes == 69)
                check(Build.FINGERPRINT.isNotBlank() && Build.FINGERPRINT.none { it.isWhitespace() })
                report("kind=fixture n=$n sdk=${Build.VERSION.SDK_INT} sqlite=$version fts4=true " +
                    "variant=${variant.tag} hardware=${Build.HARDWARE} qemu=1 abi=x86_64 " +
                    "image=${Build.FINGERPRINT} " +
                    "root_bytes=$rootBytes db_bytes=$bytes page=73 repeats=$repeats warmups=2")
                check(version == "3.32.2") { "Unexpected API 31 SQLite engine" }
                for (probe in cases) reportCounts(db, n, probe)
                measure(db, n, repeats, expected)
                verifyBoundaries(db, n, expected.getValue(cases.first()))
            }
        } finally {
            app.deleteDatabase(name)
        }
        check(files.all { Files.notExists(it, LinkOption.NOFOLLOW_LINKS) })
        report("kind=complete n=$n cases=${cases.size} pairs=${cases.size * repeats} cleanup=1")
    }

    private fun reportCounts(db: SQLiteDatabase, n: Int, query: Probe) {
        val match = SearchQuery.parse(query.text).match
        fun count(sql: String) = db.rawQuery(sql, arrayOf(match)).use {
            check(it.moveToFirst())
            it.getInt(0)
        }
        val sql = "SELECT COUNT(*) FROM grams WHERE grams MATCH ?"
        val total = count(sql)
        val recent = count("$sql AND docid>${SearchPlanSql.CUTOFF}")
        val files = "SELECT COUNT(*) FROM files WHERE ${SearchPlanSql.FULL_FTS}"
        val ranked = count(SearchPlanSql.candidate(files, variant, 1))
        check(recent in 73..minOf(12_288, total) && ranked == recent)
        report("kind=counts n=$n case=${query.label} full_fts=$total recent_fts=$recent ranked_fts=$ranked")
    }

    // Untimed. Both variants must read the same transaction on this thread. Never commit
    // the changes, and check the original page again before deleting the isolated fixture.
    private fun verifyBoundaries(db: SQLiteDatabase, n: Int, expected: List<Entry>) {
        val probe = cases.first()
        check(probe.residue == 0 && probe.text == "bysj")
        fun checkPage(ids: List<Long>, hits: Int) {
            val access = Grants(listOf(root))
            val base = Sample()
            val trial = Sample()
            val full = base.read(db, access, CancellationSignal(), probe.text, false)
            val page = trial.read(db, access, CancellationSignal(), probe.text, true)
            check(full == page && page.size == 73 && page.map(Entry::id) == ids)
            check(base.route == "full" && base.headRows == 4 && trial.headRows == 4)
            check(trial.rankedRows == hits && trial.recent > 0)
            check(if (hits == 73) trial.route == "recent" && trial.full == 0L
                else trial.route == "full" && trial.full > 0)
            if (hits == 73) check(page == expected)
        }
        val ids = expected.map(Entry::id)
        db.beginTransactionNonExclusive()
        try {
            db.compileStatement("UPDATE files SET event_time=? WHERE id BETWEEN 2 AND 34").use {
                it.bindLong(1, expected.last().eventTime + 1L)
                check(it.executeUpdateDelete() == 33)
            }
            checkPage(ids, 73)
        } finally {
            db.endTransaction()
        }
        val low = n - 12_288
        val high = low + 24 * 128
        val surviving = (n downTo 1).asSequence().filter { it % 128 == 1 && (it <= low || it > high) }
            .take(73).map { it.toLong() }.toList()
        check(surviving.take(72) == ids.take(72) && surviving.last() != ids.last())
        db.beginTransactionNonExclusive()
        try {
            db.compileStatement("UPDATE files SET event_time=0 WHERE id>? AND id<=? AND id%128=1").use {
                it.bindLong(1, low.toLong())
                it.bindLong(2, high.toLong())
                check(it.executeUpdateDelete() == 24)
            }
            checkPage(surviving, 72)
        } finally {
            db.endTransaction()
        }
        checkPage(ids, 73)
        report("kind=boundaries n=$n promoted=33 ranked_rows=73 demoted=24 short_rows=72 fallback=1 restored=1")
    }

    private suspend fun measure(db: SQLiteDatabase, n: Int, repeats: Int, expected: Map<Probe, List<Entry>>) {
        val access = QueryAccess().apply { replace(listOf(root)) }
        val series = mutableMapOf<Pair<Probe, Boolean>, MutableList<Sample>>()
        for (pair in -2 until repeats) {
            for ((i, probe) in cases.withIndex()) {
                for (position in 0..1) {
                    val guarded = (pair + i + position) % 2 != 0
                    val sample = Sample()
                    val start = SystemClock.elapsedRealtimeNanos()
                    val page = access.read { grants, signal ->
                        sample.read(db, grants, signal, probe.text, guarded)
                    }
                    sample.total = SystemClock.elapsedRealtimeNanos() - start
                    check(page == expected.getValue(probe)) { "Incorrect page for ${probe.label}" }
                    val route = if (probe.residue == 4) "head" else if (guarded) "recent" else "full"
                    check(sample.route == route && sample.total > 0)
                    check(sample.headRows == if (probe.residue == 4) 73 else 4)
                    if (pair >= 0) series.getOrPut(probe to guarded) { mutableListOf() }.add(sample)
                }
            }
        }
        for ((key, samples) in series) {
            val (probe, guarded) = key
            val first = if (cases.indexOf(probe) % 2 == 0) "base" else "trial"
            val arm = if (guarded) "trial" else "base"
            check(samples.size == repeats)
            fun ns(get: (Sample) -> Long) = samples.joinToString(",") { get(it).toString() }
            report("kind=series n=$n case=${probe.label} arm=$arm first=$first route=${samples.first().route} " +
                "head_rows=${samples.first().headRows} total_ns=${ns { it.total }} head_ns=${ns { it.head }} " +
                "recent_ns=${ns { it.recent }} full_ns=${ns { it.full }} " +
                "fill_ns=${ns { it.fill }} decode_ns=${ns { it.decode }}")
        }
    }

    private data class Probe(val label: String, val text: String, val residue: Int)

    private class Sample {
        var total = 0L
        var head = 0L
        var recent = 0L
        var full = 0L
        var fill = 0L
        var decode = 0L
        var headRows = 0
        var rankedRows = 0
        var route = "head"

        fun read(
            db: SQLiteDatabase, grants: Grants, signal: CancellationSignal, text: String, guarded: Boolean
        ): List<Entry> {
            val query = SearchQuery.parse(text)
            check(query.match.isNotEmpty() && !query.pendingOnly && query.sizePredicates.isEmpty())
            val verify = (listOf(grants.sql, "pending=0", "hidden=0") + query.clauses).joinToString(" AND ")
            val args = grants.roots + query.values
            val end = " ORDER BY ${Sort.NEWEST.sql} LIMIT ? OFFSET ?"
            val start = SystemClock.elapsedRealtimeNanos()
            val prefix = "SELECT $COLUMNS FROM ${Sort.NEWEST.orderedPrefix()} WHERE files.id=head.hit AND $verify$end"
            val hits = rows(db, signal, prefix, listOf("512") + args)
            head = SystemClock.elapsedRealtimeNanos() - start
            headRows = hits.size
            if (hits.size == 73) return hits
            val sql = "SELECT $COLUMNS FROM files WHERE $verify AND ${SearchPlanSql.FULL_FTS}$end"
            val values = args + query.match
            if (guarded && hits.size >= 4 && SearchPlanSql.eligible(
                    hits.size, hits.first().id, hits.last().id,
                    (1 until hits.size).all { hits[it - 1].id > hits[it].id }, true
                )) {
                val before = SystemClock.elapsedRealtimeNanos()
                val bounded = SearchPlanSql.candidate(sql, variant, values.size)
                val candidates = rows(db, signal, bounded, values)
                recent = SystemClock.elapsedRealtimeNanos() - before
                rankedRows = candidates.size
                if (candidates.size == 73) {
                    route = "recent"
                    return candidates
                }
            }
            route = "full"
            val before = SystemClock.elapsedRealtimeNanos()
            return rows(db, signal, sql, values).also { full = SystemClock.elapsedRealtimeNanos() - before }
        }

        private fun rows(
            db: SQLiteDatabase, signal: CancellationSignal, sql: String, values: List<String>
        ): List<Entry> {
            signal.throwIfCanceled()
            return db.rawQuery(sql, (values + "73" + "0").toTypedArray(), signal).use { cursor ->
                val start = SystemClock.elapsedRealtimeNanos()
                val count = cursor.count
                val filled = SystemClock.elapsedRealtimeNanos()
                fill += filled - start
                val result = ArrayList<Entry>(count)
                while (cursor.moveToNext()) {
                    signal.throwIfCanceled()
                    result.add(cursor.entry())
                }
                decode += SystemClock.elapsedRealtimeNanos() - filled
                result
            }
        }
    }

    private companion object {
        val variant = SearchPlanVariant.RANKED
    }
}
