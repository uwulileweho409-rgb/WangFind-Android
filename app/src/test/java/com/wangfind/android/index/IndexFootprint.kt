package com.wangfind.android.index

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException

/** Byte counts for the generated benchmark DB only. Run after all timed measurements. */
internal object IndexFootprint {
    fun append(helper: IndexDatabase, rows: Int, output: StringBuilder) {
        val db = helper.readableDatabase
        val page = db.number("PRAGMA page_size")
        val total = db.number("PRAGMA page_count")
        val free = db.number("PRAGMA freelist_count")
        check(page > 0 && total > 0 && free in 0..total)
        output.appendLine("# footprint page_bytes=$page allocated_pages=$total free_pages=$free " +
            "occupied_bytes=${page * (total - free)}")
        db.rawQuery(
            """SELECT COUNT(*),
                SUM(length(CAST(path AS BLOB))), SUM(length(CAST(parent AS BLOB))),
                SUM(length(CAST(name AS BLOB))), SUM(length(CAST(search_key AS BLOB))),
                SUM(CASE WHEN instr(search_key,char(31))=0 THEN 0
                    ELSE length(CAST(substr(search_key,instr(search_key,char(31))) AS BLOB)) END)
                FROM files""", null
        ).use { row ->
            check(row.moveToFirst() && row.getInt(0) == rows)
            check(row.getLong(4) >= row.getLong(5))
            output.appendLine("# raw path_bytes=${row.getLong(1)} parent_bytes=${row.getLong(2)} " +
                "name_bytes=${row.getLong(3)} search_key_bytes=${row.getLong(4)} " +
                "alias_bytes_in_key=${row.getLong(5)}")
        }
        if (helper.fts) {
            val tokens = db.number("SELECT SUM(length(CAST(tokens AS BLOB))) FROM grams")
            val blocks = db.number("SELECT COALESCE(SUM(length(block)),0) FROM grams_segments")
            val roots = db.number("SELECT COALESCE(SUM(length(root)),0) FROM grams_segdir")
            check(tokens > 0 && blocks + roots > 0)
            output.appendLine("# fts token_bytes=$tokens segment_bytes=$blocks root_bytes=$roots")
        }
        // Android can omit compiler diagnostics while still including the dbstat module.
        try {
            db.rawQuery(
                """SELECT name, SUM(pgsize), SUM(payload), SUM(unused) FROM dbstat
                    GROUP BY name ORDER BY SUM(pgsize) DESC, name""", null
            ).use { cursor ->
                var physical = 0L
                while (cursor.moveToNext()) {
                    physical += cursor.getLong(1)
                    output.appendLine("# dbstat table=${cursor.getString(0)} bytes=${cursor.getLong(1)} " +
                        "payload=${cursor.getLong(2)} unused=${cursor.getLong(3)}")
                }
                check(physical in page..(page * total))
            }
        } catch (error: SQLiteException) {
            if (!error.message.orEmpty().contains("no such table: dbstat", ignoreCase = true)) throw error
            output.appendLine("# dbstat unavailable reason=table_absent")
        }
    }

    private fun SQLiteDatabase.number(sql: String): Long = rawQuery(sql, null).use { cursor ->
        check(cursor.moveToFirst())
        cursor.getLong(0)
    }
}
