package com.wangfind.android.storage

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.UUID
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
class DirectoryBookUpgradeTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val name = "discovery-${UUID.randomUUID()}.db"
    private val root = "/storage/test"
    private val retained = File(root, "文档")
    private val partial = File(root, "下载")

    @After fun removeTestDatabase() {
        context.deleteDatabase(name)
    }

    @Test fun v1UpgradeKeepsPublishedAndInterruptedCheckpointsDistinct() {
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
            db.execSQL("""CREATE TABLE directories (
                path TEXT PRIMARY KEY, root TEXT NOT NULL, stamp INTEGER NOT NULL DEFAULT 0,
                checked INTEGER NOT NULL DEFAULT 0, staging INTEGER NOT NULL DEFAULT 0
            )""")
            db.execSQL("CREATE INDEX roots ON directories(root, path)")
            for ((folder, batch) in listOf(retained to 0, partial to 1)) {
                db.execSQL("INSERT INTO directories VALUES (?,?,42,123,?)", arrayOf(folder.path, root, batch))
            }
            db.version = 1
        }
        DirectoryBook(context, name).use { book ->
            assertEquals(2, book.readableDatabase.version)
            assertEquals(2, book.page(root, "").size)
            assertTrue(book.current(root, retained, 42))
            assertFalse(book.current(root, partial, 42))
            assertTrue(book.incompleteScopes(root).isEmpty())
            assertTrue(book.unconfirmed(root).isEmpty())
            book.invalidateInterrupted(root)
            assertEquals(listOf(partial), book.unconfirmed(root))
            assertTrue(book.current(root, retained, 42))
        }
    }

    @Test fun readOnlyLegacyV2PageReturnsScopedCheckpointsWithoutOptionalProofTable() {
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
            db.execSQL("""CREATE TABLE directories (
                path TEXT PRIMARY KEY, root TEXT NOT NULL, stamp INTEGER NOT NULL DEFAULT 0,
                checked INTEGER NOT NULL DEFAULT 0, staging INTEGER NOT NULL DEFAULT 0, reopened TEXT
            )""")
            db.execSQL("INSERT INTO directories VALUES (?,?,42,123,0,NULL)", arrayOf(retained.path, root))
            db.execSQL("INSERT INTO directories VALUES (?,?,43,124,9,NULL)", arrayOf(partial.path, root))
            db.execSQL("INSERT INTO directories VALUES (?,?,42,123,0,NULL)", arrayOf("/other/private", "/other"))
            db.version = 2
        }
        SQLiteDatabase.openDatabase(context.getDatabasePath(name).path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            assertTrue(db.isReadOnly)
            DirectoryBook(context, name).use { book ->
                val page = book.readPage(db, root, "")
                assertEquals(listOf(partial.path, retained.path).sorted(), page.map { it.path })
                assertTrue(page.all { it.proof == null })
                assertTrue(page.first { it.path == partial.path }.staged)
                assertFalse(page.first { it.path == retained.path }.staged)
                assertTrue(book.readPage(db, root, page.last().path).isEmpty())
            }
        }
    }

    @Test fun directoryProofIsVisibleOnlyAfterTheCorrespondingCommit() {
        DirectoryBook(context, name).use { book ->
            book.stage(root, partial, 42L, 123L, 1L, proof = "first")
            assertNull(book.page(root, "").single().proof)
            book.commit(root, 1L)
            assertEquals("first", book.page(root, "").single().proof)
            book.stage(root, partial, 42L, 125L, 2L, proof = "second")
            assertNull(book.page(root, "").single().proof)
            book.invalidateInterrupted(root)
            assertNull(book.page(root, "").single().proof)
            book.stage(root, partial, 42L, 126L, 3L, proof = "third")
            book.commit(root, 3L)
            assertEquals("third", book.page(root, "").single().proof)
            book.forget(partial.path)
            assertTrue(book.page(root, "").isEmpty())
        }
    }

    @Test fun pendingScopeSurvivesAnInterruptedWriteAndClearsOnlyOnRevisit() {
        val old = ReopenedScope(listOf("*.note", "网上资料/下载", "旧 \"档\""), 4192L)
        DirectoryBook(context, name).use { book ->
            book.stage(root, partial, 0L, 0L, 1L, old)
        }
        DirectoryBook(context, name).use { book ->
            book.invalidateInterrupted(root)
            val resumed = book.incompleteScopes(root).getValue(partial.path)
            assertEquals(old.since, resumed.since)
            assertEquals(old.rules, resumed.rules)
            assertTrue(resumed.historical(File(partial, "坐标.note"), 0L, old.since))
            assertTrue(book.incompleteScopes("/storage/other").isEmpty())
            assertEquals(listOf(partial), book.unconfirmed(root))
            book.stage(root, partial, 13L, 17L, 2L, resumed)
            assertEquals(old.since, book.incompleteScopes(root).getValue(partial.path).since)
            book.commit(root, 2L)
        }
        DirectoryBook(context, name).use { book ->
            assertTrue(book.current(root, partial, 13))
            assertTrue(book.incompleteScopes(root).isEmpty())
        }
    }

    @Test fun malformedScopeDoesNotHideOtherWorkOrMakeCheckpointClean() {
        DirectoryBook(context, name).use { book ->
            book.stage(root, partial, 0L, 0L, 1L)
            book.stage(root, retained, 0L, 0L, 1L, ReopenedScope(listOf("*.md"), 100L))
            book.writableDatabase.execSQL("UPDATE directories SET reopened='[0]' WHERE path=?", arrayOf(partial.path))
            book.commit(root, 1L)
            assertEquals(setOf(retained.path), book.incompleteScopes(root).keys)
            assertEquals(setOf(partial, retained), book.unconfirmed(root).toSet())
        }
    }

    @Test fun successiveReopeningsRetainSeparateSystemTimesAndPatternLimits() {
        val a = ReopenedScope(List(99) { "a$it" } + "*.a", 1000L)
        val b = ReopenedScope(List(99) { "b$it" } + "归档", 3000L)
        val retained = checkNotNull(ReopenedScope.parse(a.plus(b).encode()))
        val child = File(partial, "归档")
        assertEquals(200, retained.rules.size)
        assertEquals(0L, retained.directoryCutoff(partial, root))
        assertEquals(3000L, retained.directoryCutoff(child, root))
        assertTrue(retained.historical(File(partial, "文.a"), 0, 900L))
        assertFalse(retained.historical(File(partial, "文.a"), 0, 1001L))
        assertFalse(retained.historical(File(partial, "文.b"), 0, 0))
        assertTrue(retained.historical(File(child, "文.b"), 3000L, 2800L))
        assertFalse(retained.historical(File(child, "文.b"), 3000L, 3200L))
        val overflow = retained.plus(ReopenedScope(List(100) { "c$it" }, 4000L))
        assertEquals(listOf("*"), overflow.rules)
        assertTrue(overflow.historical(File(child, "文.b"), 0L, 0L))
        assertFalse(overflow.historical(File(child, "文.b"), 0L, 4500L))
    }
}
