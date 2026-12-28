package com.wangfind.android.index

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.model.Sort
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class InboxOrderMigrationTest {
    private val app get() = ApplicationProvider.getApplicationContext<Context>()
    private val name = "home-upgrade-${UUID.randomUUID()}.db"
    private val root = "/synthetic/main"

    @After fun cleanup() {
        app.deleteDatabase(name)
    }

    private fun v4(conflict: Boolean = false) {
        IndexDatabase(app, name).use { schema ->
            app.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
                for (v in 1..4) schema.install(db, "schema-$v")
                db.execSQL("INSERT INTO volumes VALUES (?,1)", arrayOf(root))
                db.execSQL("INSERT INTO history(query) VALUES ('synthetic')")
                db.execSQL("INSERT INTO media_holds VALUES (1,'volume','object',42,70,5,1,90,0,70)")
                db.execSQL(
                    """INSERT INTO files(id,path,parent,root,name,dir,size,modified,mime,ext,kind,
                       source,evidence,confidence,added,seen,confirmed,identity,hidden,pending,
                       baseline,event_time,search_key,stamp) VALUES
                       (7,?,?,?,'old.pdf',0,42,1000,'application/pdf','pdf','文档','下载','',0,0,90,
                        90,'',0,0,1,1000,'old.pdf',1),
                       (9,?,?,?,'new.pdf',0,12,10,'application/pdf','pdf','文档','下载','',0,0,100,
                        100,'',0,0,0,100,'new.pdf',2)""",
                    arrayOf("$root/old.pdf", root, root, "$root/new.pdf", root, root)
                )
                if (conflict) db.execSQL("CREATE INDEX by_inbox ON files(size)")
                db.version = 4
            }
        }
    }

    private fun verifyRows(db: SQLiteDatabase) {
        db.rawQuery("SELECT id,event_time,baseline FROM files ORDER BY id", null).use { c ->
            assertEquals(2, c.count)
            assertTrue(c.moveToFirst())
            assertEquals(listOf(7, 1000, 1), List(3) { c.getInt(it) })
            assertTrue(c.moveToNext())
            assertEquals(listOf(9, 100, 0), List(3) { c.getInt(it) })
        }
        db.rawQuery("SELECT query FROM history", null).use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("synthetic", c.getString(0))
        }
        db.rawQuery("SELECT pending FROM media_holds", null).use { c ->
            assertEquals(1, c.count)
            assertTrue(c.moveToFirst())
            assertEquals(5, c.getInt(0))
        }
    }

    private fun verifyUpgraded() {
        IndexDatabase(app, name).use { schema ->
            val db = schema.writableDatabase
            assertEquals(5, db.version)
            verifyRows(db)
            val query = "SELECT $COLUMNS FROM files WHERE root IN (?) AND pending=0 AND hidden=0 " +
                "AND dir=0 ORDER BY baseline ASC,${Sort.NEWEST.sql} LIMIT 73 OFFSET 0"
            val plan = db.rawQuery("EXPLAIN QUERY PLAN $query", arrayOf(root)).use { c ->
                buildList { while (c.moveToNext()) add(c.getString(3)) }.joinToString()
            }
            assertTrue(plan, "by_inbox" in plan)
            assertFalse(plan, "TEMP B-TREE" in plan)
        }
    }

    @Test fun upgradeKeepsHistoricalTimesAndRetainedMediaAndUsesAnOrderedPlan() = runBlocking<Unit> {
        v4()
        verifyUpgraded()
        FileIndex(app, name).use { index ->
            index.setRoots(setOf(root))
            assertTrue(index.isReady(root))
            assertEquals(listOf(9L, 7L), index.search("", Sort.NEWEST, 73, inbox = true).map { it.id })
            assertEquals(listOf(7L, 9L), index.search("", Sort.NEWEST, 73).map { it.id })
        }
    }

    @Test fun failedDdlKeepsTheOriginalVersionAndRowsForARetry() {
        v4(conflict = true)
        assertThrows(SQLiteException::class.java) {
            IndexDatabase(app, name).use { it.writableDatabase }
        }
        app.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
            assertEquals(4, db.version)
            verifyRows(db)
            db.execSQL("DROP INDEX by_inbox")
        }
        verifyUpgraded()
    }
}
