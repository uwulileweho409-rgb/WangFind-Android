package com.wangfind.android.index

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.os.Build
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import org.junit.runner.RunWith

/** Probe the device SQLite implementation. A compile option alone is not a functional test. */
@RunWith(AndroidJUnit4::class)
class IndexTokenizerDeviceTest {
    @Test fun createInsertAndMatchShortChineseQueries() {
        SQLiteDatabase.create(null).use { db ->
            val sqlite = db.rawQuery("SELECT sqlite_version()", null).use {
                check(it.moveToFirst())
                it.getString(0)
            }
            val options = db.rawQuery("PRAGMA compile_options", null).use { c ->
                buildSet<String> {
                    if (c.columnCount > 0) while (c.moveToNext()) add(c.getString(0))
                }
            }
            fun advertised(option: String) = if (options.isEmpty()) "unknown" else (option in options).toString()
            report("sdk=${Build.VERSION.SDK_INT} hardware=${Build.HARDWARE} sqlite=$sqlite " +
                "option_count=${options.size} advertised4=${advertised("ENABLE_FTS4")} " +
                "advertised5=${advertised("ENABLE_FTS5")} advertised_dbstat=${advertised("ENABLE_DBSTAT_VTAB")}")
            probeDbstat(db)
            val text = "毕业设计 bysj"
            if (create(db, "four", "fts4(body, tokenize=simple, matchinfo=fts3)")) {
                val hits = match(db, "four", Grams.index(text)) {
                    Grams.query(it, false).joinToString(" ")
                }
                check(hits.all { it == 1 })
            }
            if (create(db, "five", "fts5(body)")) {
                val hits = match(db, "five", text)
                check(hits[0] == 1 && hits.last() == 1)
                if (create(db, "triple", "fts5(body, tokenize='trigram')")) {
                    val triples = match(db, "triple", text)
                    check(triples[0] == 1 && triples[3] == 1 && triples[4] == 1)
                }
            } else {
                report("table=triple skipped=no_fts5")
            }
        }
    }

    private fun probeDbstat(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE fixture(id INTEGER PRIMARY KEY)")
        db.execSQL("INSERT INTO fixture DEFAULT VALUES")
        try {
            db.rawQuery("SELECT SUM(pgsize) FROM dbstat WHERE name='fixture'", null).use { rows ->
                check(rows.moveToFirst() && rows.getLong(0) > 0)
                report("table=dbstat available=true fixture_bytes=${rows.getLong(0)}")
            }
        } catch (error: SQLiteException) {
            if (!error.message.orEmpty().contains("no such table: dbstat", ignoreCase = true)) throw error
            report("table=dbstat available=false reason=table_absent")
        }
    }

    private fun create(db: SQLiteDatabase, table: String, module: String): Boolean {
        try {
            db.execSQL("CREATE VIRTUAL TABLE $table USING $module")
            return true
        } catch (error: SQLiteException) {
            val message = error.message.orEmpty().lowercase()
            val reason = when {
                "no such module: ${module.substringBefore('(')}" in message -> "module_absent"
                table == "triple" && "no such tokenizer: trigram" in message -> "tokenizer_absent"
                else -> throw error
            }
            report("table=$table available=false reason=$reason")
            return false
        }
    }

    private fun match(
        db: SQLiteDatabase, table: String, text: String, expression: (String) -> String = { "\"$it\"" }
    ): List<Int> {
        db.execSQL("INSERT INTO $table(body) VALUES(?)", arrayOf(text))
        fun count(term: String): Int = db.rawQuery(
            "SELECT COUNT(*) FROM $table WHERE $table MATCH ?", arrayOf(expression(term))
        ).use {
            check(it.moveToFirst())
            it.getInt(0)
        }
        val hits = listOf("毕业设计", "业", "业设", "业设计", "bysj").map(::count)
        check(count("无匹配") == 0)
        report("table=$table available=true whole=${hits[0]} one=${hits[1]} two=${hits[2]} " +
            "three=${hits[3]} initials=${hits[4]} negative=0")
        return hits
    }

    private fun report(text: String) {
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("stream", "WF_TOKENIZER $text\n")
        })
    }
}
