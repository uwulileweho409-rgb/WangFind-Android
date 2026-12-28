package com.wangfind.android.index

import android.content.Context
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper

/**
 * Only derived data and local history live here. The corruption handler is restricted
 * to a single app-private database. It never follows a path taken from a files row.
 */
internal class IndexDatabase(
    private val app: Context,
    name: String
) : SQLiteOpenHelper(
    app, name, null, 5, DatabaseErrorHandler { damaged ->
        // Android retries openInner() on the SAME SQLiteDatabase after an open-time
        // corruption callback. Closing a not-yet-open handle exhausts its refcount.
        if (damaged.isOpen) runCatching { damaged.close() }
        SQLiteDatabase.deleteDatabase(app.getDatabasePath(name))
    }
) {
    init {
        require(name.matches(Regex("""[a-zA-Z0-9_-]+\.db""")))
        setWriteAheadLoggingEnabled(true)
    }

    @Volatile var fts = false
        private set

    internal fun install(db: SQLiteDatabase, asset: String) {
        val ddl = app.assets.open("database/$asset.sql").bufferedReader().use { it.readText() }
        for (statement in ddl.split("-- next")) {
            if (statement.isNotBlank()) db.execSQL(statement.trim())
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        install(db, "schema-1")
        install(db, "schema-2")
        install(db, "schema-3")
        install(db, "schema-4")
        install(db, "schema-5")
        try {
            install(db, "fts")
        } catch (error: SQLiteException) {
            // A vendor without FTS4 can still query indexed metadata, with higher latency.
            // Disk-full errors and other failures must roll back schema creation.
            if (!error.message.orEmpty().contains("no such module: fts4", ignoreCase = true)) throw error
        }
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        check(oldVersion in 1..4 && newVersion == 5)
        if (oldVersion == 1) install(db, "schema-2")
        if (oldVersion < 3) install(db, "schema-3")
        if (oldVersion < 4) {
            install(db, "schema-4")
            if (oldVersion == 3) MediaHolds.migrate(db)
        }
        install(db, "schema-5")
    }

    override fun onOpen(db: SQLiteDatabase) {
        fts = db.rawQuery(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name='grams'", null
        ).use { it.moveToFirst() }
    }
}
