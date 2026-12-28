package com.wangfind.android.index

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.withContext
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.ReflectorObject
import org.robolectric.util.reflector.Direct
import org.robolectric.util.reflector.ForType

private val currentProbe = ThreadLocal<PrefixProbe>()

@ForType(SQLiteDatabase::class)
interface PrefixDatabaseCall {
    @Direct
    fun rawQuery(sql: String, args: Array<String>?, signal: CancellationSignal?): Cursor
}

/** Both arms invoke the real API 31 method with its original signal. Only the window bind changes. */
@Implements(SQLiteDatabase::class)
class PrefixProbeDatabase {
    @field:ReflectorObject private lateinit var database: PrefixDatabaseCall

    @Implementation
    protected fun rawQuery(sql: String, args: Array<String>?, signal: CancellationSignal?): Cursor {
        currentProbe.get()?.beforeQuery(sql, args, signal)
        return database.rawQuery(sql, args, signal)
    }
}

internal class PrefixProbe(private val plan: PrefixPlan, private val dot: Boolean) {
    private val case = plan.case
    private val inputWindow = case.original.toString()
    private val targetWindow = if (dot) case.candidate.toString() else inputWindow
    private var sawPrefix = false
    private var sawFts = false
    private var cancellation: CancellationSignal? = null
    @Volatile var ftsWorker: Thread? = null
        private set

    fun beforeQuery(sql: String, args: Array<String>?, signal: CancellationSignal?) {
        if (!sql.startsWith("SELECT $COLUMNS FROM ")) return
        val bind = checkNotNull(args)
        check(checkNotNull(signal) === (cancellation ?: signal))
        cancellation = signal
        check(bind[bind.lastIndex - 1].toInt() == case.limit && bind.last().toInt() == case.offset)
        if (" AS head CROSS JOIN files " in sql) {
            check(!sawPrefix && !sawFts && case.original > 0 && bind.first() == inputWindow)
            sawPrefix = true
            bind[0] = targetWindow
        } else {
            check(!sawFts && "id IN (SELECT docid FROM grams WHERE grams MATCH ?)" in sql)
            sawFts = true
            ftsWorker = Thread.currentThread()
        }
    }

    fun verifiedCancellation() = sawPrefix && sawFts && cancellation?.isCanceled == true

    suspend fun measure(index: FileIndex): Long = withContext(currentProbe.asContextElement(this)) {
        val start = System.nanoTime()
        val rows = case.search(index)
        val elapsed = System.nanoTime() - start
        check(elapsed > 0)
        check(sawPrefix == (case.original > 0) && sawFts == plan.needsFts(dot)) {
            "Unexpected SQL route for ${case.label}, candidate=$dot, prefix=$sawPrefix, fts=$sawFts"
        }
        check(rows == plan.page) { "Wrong result, order or metadata for ${case.label}, candidate=$dot" }
        elapsed
    }
}
