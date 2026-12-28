package com.wangfind.android.storage

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.FileNotFoundException
import java.util.UUID

/**
 * A recipient gets an opaque ID, not the path of a user's volume, folder or account.
 * The SAF registry is independent from the rebuildable search database.
 * Local row lookup does not authorize access. Every use revalidates the live path and stat.
 */
internal class DocumentRegistry(
    context: Context,
    name: String = "document-grants.db"
) : SQLiteOpenHelper(context.applicationContext, name, null, 1) {
    init { setWriteAheadLoggingEnabled(true) }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE grants(token TEXT PRIMARY KEY, path TEXT UNIQUE NOT NULL, version TEXT NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, from: Int, to: Int) {
        error("Missing document registry migration")
    }

    data class Record(val path: String, val version: String)

    fun lookup(token: String): Record? {
        if (token.length != 36) return null
        return readableDatabase.rawQuery("SELECT path,version FROM grants WHERE token=?", arrayOf(token)).use {
            if (it.moveToFirst()) Record(it.getString(0), it.getString(1)) else null
        }
    }

    /** Individual grants use the same path as directory pages to avoid token races. */
    fun issue(records: List<Record>): List<String> {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        return try {
            val tokens = records.map { record ->
                val prior = db.rawQuery("SELECT token,version FROM grants WHERE path=?", arrayOf(record.path)).use {
                    if (it.moveToFirst() && record.version == it.getString(1)) it.getString(0) else null
                }
                prior ?: UUID.randomUUID().toString().also { value ->
                    db.delete("grants", "path=?", arrayOf(record.path))
                    db.insertOrThrow("grants", null, ContentValues().apply {
                        put("path", record.path)
                        put("version", record.version)
                        put("token", value)
                    })
                }
            }
            db.setTransactionSuccessful()
            tokens
        } finally {
            db.endTransaction()
        }
    }

    companion object {
        fun record(path: String, facts: Facts): Record {
            if (facts.identity.isBlank()) throw FileNotFoundException("文件身份不可核验")
            val suffix = if (facts.directory) "d" else "f.${facts.bytes}.${facts.modified}"
            return Record(path, "${facts.identity}.$suffix")
        }
    }
}
