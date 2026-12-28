package com.wangfind.android.index

import android.app.Application
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/**
 * SQL-only control vs candidate on byte-identical copies of the real schema.
 * Both databases are disposable, closed before copying, and contain synthetic rows.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class WriteMaintenanceIndexStressProfileTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val full = !System.getenv("WF_INDEX_STRESS").isNullOrBlank()
    private val count = if (full) 100_000 else 768
    private val rounds = if (full) 21 else 2
    private val batch = 192
    private val fields = listOf("path", "parent", "root", "name", "dir", "size", "modified", "mime",
        "ext", "kind", "source", "evidence", "confidence", "added", "seen", "confirmed", "identity",
        "hidden", "pending", "baseline", "event_time", "search_key", "stamp")
    private val width = fields.joinToString(",")
    private val mtime = fields.indexOf("modified")
    private val sizeColumn = fields.indexOf("size")
    private val confirmed = fields.indexOf("confirmed")
    private val stamp = fields.indexOf("stamp")

    private data class Row(val id: Long, val values: List<Any>)
    private data class Cost(val elapsed: Long, val frames: Long)
    private enum class Change { CONFIRM, MTIME, LENGTH_AND_MTIME }

    @Test fun compareColumnSetsAndFtsMerge() = runBlocking<Unit> {
        val baseline = context.getDatabasePath("wf-stress-${UUID.randomUUID()}.db").canonicalFile
        val variant = context.getDatabasePath("wf-stress-${UUID.randomUUID()}.db").canonicalFile
        check(baseline != variant && !baseline.exists() && !variant.exists())
        val corpus = IndexStressCorpus(count)
        try {
            IndexStressMetrics(count, full, "maintenance").use { report ->
                FileIndex(context, baseline.name).use { index ->
                    index.setRoots(setOf(corpus.root))
                    val scan = index.begin(corpus.root, true)
                    for (i in 0 until count step batch) {
                        index.upsert(scan, List(minOf(batch, count - i)) {
                            corpus.row(i + it, IndexStressCorpus.Pass.INSERT)
                        })
                    }
                    index.finish(scan, true)
                    assertEquals(count.toLong(), index.stats().count)
                    index.maintenance()
                }
                IndexDatabase(context, baseline.name).use {
                    checkpoint(it.writableDatabase, truncate = true)
                }
                check(baseline.isFile && File(baseline.path + "-wal").length() == 0L)
                baseline.copyTo(variant, overwrite = false)
                IndexDatabase(context, baseline.name).use { left ->
                    IndexDatabase(context, variant.name).use { right ->
                        val control = left.writableDatabase
                        val candidate = right.writableDatabase
                        assertEquals(left.fts, right.fts)
                        val journal = control.rawQuery("PRAGMA journal_mode", null).use {
                            check(it.moveToFirst())
                            it.getString(0)
                        }
                        report.line("# sql journal=$journal page_bytes=${control.pageSize} rounds=$rounds " +
                            "rows_per_update=$batch fts4=${left.fts}")
                        for (kind in Change.entries) compare(control, candidate, kind, report)
                        checkpoint(control, truncate = true)
                        checkpoint(candidate, truncate = true)
                    }
                }
                report.memory("after_updates")
                if (report.linux) for ((label, db) in listOf("wide" to baseline, "narrow" to variant)) {
                    report.line("# distribution case=$label")
                    report.line(report.inspect(db, "profile"))
                }
                IndexDatabase(context, variant.name).use { helper ->
                    val db = helper.writableDatabase
                    if (helper.fts) {
                        profile(db, report, "before")
                        checkpoint(db, truncate = true)
                        val start = System.nanoTime()
                        db.execSQL("INSERT INTO grams(grams) VALUES('optimize')")
                        val elapsed = System.nanoTime() - start
                        val frames = checkpoint(db)
                        report.line("# merge total_ns=$elapsed frames=$frames")
                        profile(db, report, "after")
                        db.execSQL("INSERT INTO grams(grams) VALUES('integrity-check')")
                        checkpoint(db, truncate = true)
                    }
                }
                if (report.linux) {
                    report.line("# distribution case=merged")
                    report.line(report.inspect(variant, "profile"))
                }
                report.memory("after_merge")
                report.line("# complete maintenance rows=$count")
            }
        } finally {
            context.deleteDatabase(baseline.name)
            context.deleteDatabase(variant.name)
        }
    }

    private fun select(db: SQLiteDatabase, first: Long): List<Row> =
        db.rawQuery("SELECT id,$width,stale FROM files WHERE id>=? ORDER BY id LIMIT $batch",
            arrayOf(first.toString())).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    check(cursor.getLong(fields.size + 1) == 0L)
                    val values = fields.indices.map { i ->
                        when (cursor.getType(i + 1)) {
                            Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(i + 1)
                            Cursor.FIELD_TYPE_STRING -> requireNotNull(cursor.getString(i + 1))
                            else -> error("Unexpected type at column $i")
                        }
                    }
                    add(Row(cursor.getLong(0), values))
                }
                check(size == batch)
            }
        }

    private fun updateRows(before: List<Row>, kind: Change): List<Row> = before.map { row ->
        val data = row.values.toMutableList()
        fun bump(column: Int, value: Long) {
            data[column] = (data[column] as Long) + value
        }
        bump(confirmed, 10_000L)
        bump(stamp, 1)
        if (kind != Change.CONFIRM) bump(mtime, 5000)
        if (kind == Change.LENGTH_AND_MTIME) bump(sizeColumn, 1)
        Row(row.id, data)
    }

    private fun compare(
        before: SQLiteDatabase, after: SQLiteDatabase, kind: Change, report: IndexStressMetrics
    ) {
        val old = ArrayList<Cost>()
        val candidateCosts = ArrayList<Cost>()
        for (i in 0 until rounds) {
            val first = 1L + (count - batch).toLong() * i / (rounds - 1)
            val initial = select(before, first)
            check(initial == select(after, first))
            val modified = updateRows(initial, kind)
            for (candidate in listOf(i % 2 == 0, i % 2 != 0)) {
                val db = if (candidate) after else before
                val proposal = apply(db, modified, kind, candidate)
                if (candidate) candidateCosts.add(proposal) else old.add(proposal)
                // Every column including search_key, baseline, pending and scan stamp.
                check(modified == select(db, first))
            }
        }
        for ((version, samples) in listOf("baseline" to old, "candidate" to candidateCosts)) {
            val label = kind.name.lowercase()
            val frames = samples.map { it.frames }
            val sorted = frames.sorted()
            fun p(pct: Int) = sorted[(sorted.size * pct + 99) / 100 - 1]
            report.samples("sql_$version", label, samples.map { it.elapsed })
            report.line("# wal change=$label case=$version frames_p50=${p(50)} frames_p95=${p(95)} " +
                "raw=${frames.joinToString(",")}")
        }
    }

    private fun apply(db: SQLiteDatabase, rows: List<Row>, kind: Change, candidate: Boolean): Cost {
        val multi = candidate && kind == Change.CONFIRM
        val columns = when {
            kind == Change.CONFIRM -> listOf(confirmed, stamp)
            !candidate -> fields.indices.toList()
            kind == Change.MTIME -> listOf(mtime, confirmed, stamp)
            else -> listOf(sizeColumn, mtime, confirmed, stamp)
        }
        val names = columns.joinToString(",") { fields[it] + "=?" }
        val target = if (multi) "id IN (${marks(rows.size)})" else "id=?"
        val sql = "UPDATE files SET $names,stale=0 WHERE $target"
        if (multi) check(rows.all { it.values[confirmed] == rows.first().values[confirmed] &&
            it.values[stamp] == rows.first().values[stamp] })
        checkpoint(db, truncate = true)
        val start = System.nanoTime()
        db.beginTransactionNonExclusive()
        try {
            db.compileStatement(sql).use { command ->
                if (multi) {
                    command.bindLong(1, rows.first().values[confirmed] as Long)
                    command.bindLong(2, rows.first().values[stamp] as Long)
                    rows.forEachIndexed { i, row -> command.bindLong(i + 3, row.id) }
                    check(command.executeUpdateDelete() == rows.size)
                } else {
                    for (row in rows) {
                        columns.forEachIndexed { i, column ->
                            when (val value = row.values[column]) {
                                is Long -> command.bindLong(i + 1, value)
                                is String -> command.bindString(i + 1, value)
                                else -> error("Unsupported binding")
                            }
                        }
                        command.bindLong(columns.size + 1, row.id)
                        check(command.executeUpdateDelete() == 1)
                    }
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        val elapsed = System.nanoTime() - start
        return Cost(elapsed, checkpoint(db))
    }

    // With a single writer and no outstanding read cursors, PASSIVE reports all
    // frames of the measured transaction. A non-WAL build returns -1, never zero.
    private fun checkpoint(db: SQLiteDatabase, truncate: Boolean = false): Long {
        val mode = if (truncate) "TRUNCATE" else "PASSIVE"
        return db.rawQuery("PRAGMA wal_checkpoint($mode)", null).use { c ->
            check(c.moveToFirst() && c.getInt(0) == 0)
            val frames = c.getLong(1)
            check(frames == c.getLong(2))
            if (truncate) check(frames <= 0)
            frames
        }
    }

    private fun profile(db: SQLiteDatabase, report: IndexStressMetrics, label: String) {
        fun number(sql: String): Long = db.rawQuery(sql, null).use { c ->
            check(c.moveToFirst())
            c.getLong(0)
        }
        val segments = number("SELECT COUNT(*) FROM grams_segdir")
        val bytes = number("SELECT COALESCE(SUM(length(block)),0) FROM grams_segments")
        val roots = number("SELECT COALESCE(SUM(length(root)),0) FROM grams_segdir")
        val free = number("PRAGMA freelist_count")
        val pages = number("PRAGMA page_count")
        report.line("# fts_merge case=$label segments=$segments block_bytes=$bytes root_bytes=$roots " +
            "pages=$pages free_pages=$free")
        val times = ArrayList<Long>()
        val args = arrayOf(Grams.query("bysj", false).joinToString(" "))
        repeat(rounds + 2) { i ->
            val start = System.nanoTime()
            db.rawQuery("SELECT COUNT(*) FROM grams WHERE grams MATCH ?", args).use { c ->
                check(c.moveToFirst() && c.getInt(0) == count)
            }
            val elapsed = System.nanoTime() - start
            if (i >= 2) times.add(elapsed)
        }
        report.samples("fts_count", label, times)
    }
}
