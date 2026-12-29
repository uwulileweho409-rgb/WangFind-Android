package com.wangfind.android.index

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.annotation.ReflectorObject

internal val searchAttempt = ThreadLocal<SearchPlanAttempt>()

// Keep the physical connection, grants and parser identical in both arms. Only
// the ranked arm exercises the real production decision after a short prefix.
// Historical experiments must observe the original unrestricted FTS fallback.
internal fun pairedSearchIndex(context: Context, name: String, deploy: Boolean = false) =
    FileIndex(context, name) { rows ->
        val current = searchAttempt.get()
        // Tiny functional fixtures force ranked SQL. A performance run always uses
        // the real scale policy, even when it rules out the candidate altogether.
        val blocked = deploy && !RankedSearch.largeEnough(rows)
        current?.observedRows = rows
        current?.blocked = blocked
        !blocked && (current == null || current.enabled && current.variant == SearchPlanVariant.RANKED)
    }

internal class SearchPlanGate(val afterShortPage: Boolean = false, val duringCount: Boolean = false) {
    val started = CountDownLatch(1)
    val release = CountDownLatch(1)
    @Volatile var signal: CancellationSignal? = null

    fun pause(active: CancellationSignal) {
        signal = active
        started.countDown()
        check(release.await(15, TimeUnit.SECONDS))
    }
}

internal class SearchPlanAttempt(
    val enabled: Boolean,
    val variant: SearchPlanVariant,
    val explain: Boolean = false,
    val gate: SearchPlanGate? = null
) {
    var route = "other"
    var probe = false
    var plan = ""
    var headCount = 0
    var recentCount = 0
    var fullRead = false
    var sequentialLiteral: String? = null
    var observedRows: Long? = null
    var blocked = false
    var countNs = 0L
    var countedDatabase: SQLiteDatabase? = null
    var signal: CancellationSignal? = null

    // This only predicts cost. A mistaken prediction cannot authorize any rows.
    // Mirror the ID order check on an already materialized FileIndex prefix.
    fun inspect(cursor: Cursor, limit: Int) {
        headCount = cursor.count
        route = if (headCount == limit) "head" else "full"
        if (headCount !in 4 until limit) return
        val column = cursor.getColumnIndexOrThrow("id")
        check(cursor.moveToFirst())
        val first = cursor.getLong(column)
        var last = first
        var ordered = true
        while (cursor.moveToNext()) {
            val id = cursor.getLong(column)
            if (id >= last) ordered = false
            last = id
        }
        cursor.moveToPosition(-1)
        // A tight cluster can be an entire newly mounted volume or source.
        probe = SearchPlanSql.eligible(headCount, first, last, ordered, variant.guarded) &&
            (variant != SearchPlanVariant.RANKED || first > 12_288L)
    }
}

/** The production parser, snapshot, grants, visibility, full fallback and native cursor are unchanged. */
@Implements(SQLiteDatabase::class)
class SearchPlanDatabase {
    @field:RealObject private lateinit var owner: SQLiteDatabase
    @field:ReflectorObject private lateinit var database: PrefixDatabaseCall

    @Implementation
    protected fun rawQuery(sql: String, args: Array<String>?, signal: CancellationSignal?): Cursor {
        val attempt = searchAttempt.get()
        if (attempt != null && signal != null && sql == "SELECT count(*) FROM files") {
            check(attempt.signal === signal && attempt.countNs == 0L)
            attempt.countedDatabase = owner
            if (attempt.gate?.duringCount == true) attempt.gate.pause(signal)
            val start = System.nanoTime()
            val cursor = database.rawQuery(sql, args, signal)
            try {
                check(cursor.count == 1)
                attempt.countNs = System.nanoTime() - start
                return cursor
            } catch (error: Throwable) {
                cursor.close()
                throw error
            }
        }
        if (attempt == null || args == null || signal == null ||
            !sql.endsWith("ORDER BY event_time DESC,id DESC LIMIT ? OFFSET ?") ||
            args.last() != "0" || args[args.lastIndex - 1] != "73") {
            return database.rawQuery(sql, args, signal)
        }
        check(attempt.signal == null || attempt.signal === signal)
        attempt.signal = signal
        if (" AS head CROSS JOIN files " in sql) {
            check(args.first() == "512")
            val cursor = database.rawQuery(sql, args, signal)
            try {
                attempt.inspect(cursor, 73)
                return cursor
            } catch (error: Throwable) {
                cursor.close()
                throw error
            }
        }
        val production = attempt.variant == SearchPlanVariant.RANKED
        // A sparse numeric literal can now use the complete metadata query
        // without MATCH. Require the actual SQL, all filters and bindings.
        // Never count a prefix, partial query or merely empty output as proof.
        val sequential = sql == "SELECT $COLUMNS FROM files NOT INDEXED WHERE root IN (?) AND " +
            "pending=0 AND hidden=0 AND instr(search_key,?)>0 ORDER BY event_time DESC,id DESC LIMIT ? OFFSET ?"
        if (production && sequential) {
            check(attempt.route == "full" && attempt.headCount == 0 && !attempt.probe)
            check(args.size == 4 && args[0] == PLAN_ROOT && SearchQuery.parse(args[1]).numericGrams)
            attempt.sequentialLiteral = args[1]
        }
        if (production && (SearchPlanSql.FULL_FTS in sql || sequential)) {
            check(!attempt.fullRead &&
                (!attempt.enabled || !attempt.probe || attempt.blocked || attempt.route == "retry"))
            attempt.fullRead = true
            if (attempt.blocked) {
                if (attempt.explain) attempt.plan = explain(sql, args, signal)
                attempt.gate?.pause(signal)
            }
        }
        val candidate = RankedSearch.MATCH in sql
        if (candidate) check(production && attempt.enabled && attempt.probe && !attempt.blocked)
        if (candidate || !production && attempt.enabled && attempt.probe && SearchPlanSql.FULL_FTS in sql) {
            // Observe production SQL verbatim. Only older experiments replace the fallback.
            val query = if (production) sql else SearchPlanSql.candidate(sql, attempt.variant, args.size - 2)
            if (attempt.explain) attempt.plan = explain(query, args, signal)
            val cursor = database.rawQuery(query, args, signal)
            var returned = false
            try {
                val gate = attempt.gate
                if (gate != null && !gate.afterShortPage) gate.pause(signal)
                attempt.recentCount = cursor.count
                if (gate != null && gate.afterShortPage) {
                    check(production && attempt.recentCount == 72)
                    gate.pause(signal)
                }
                attempt.route = if (attempt.recentCount == 73) "recent" else "retry"
                if (production || attempt.recentCount == 73) {
                    // FileIndex must reject a short production page and perform the fallback itself.
                    returned = true
                    return cursor
                }
            } finally {
                if (!returned) cursor.close()
            }
            signal.throwIfCanceled()
        }
        return database.rawQuery(sql, args, signal)
    }

    private fun explain(query: String, args: Array<String>, signal: CancellationSignal) =
        database.rawQuery("EXPLAIN QUERY PLAN $query", args, signal).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(3)) }.joinToString(" | ")
        }
}
