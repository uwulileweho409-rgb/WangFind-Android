package com.wangfind.android.index

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteFullException
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Sort
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/**
 * Independent fault injection against the bundled schema and native SQLite.
 * The isolated database and a single synthetic sentinel file are the only disk fixtures.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class IndexFaultContractTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val databaseName = "wf-fault-" + UUID.randomUUID() + ".db"
    private lateinit var index: FileIndex
    private lateinit var sandbox: File
    private val root get() = sandbox.absolutePath
    private val sentinel get() = File(sandbox, "毕业设计.pdf")
    private val document get() = entry(sentinel.name)

    private fun entry(relative: String) = Entry(
        path = root + "/" + relative, root = root, name = relative.substringAfterLast('/'),
        ext = "pdf", kind = "文档", mime = "application/pdf", modified = 1234, size = 9
    )

    @Before fun prepare() = runBlocking<Unit> {
        sandbox = Files.createTempDirectory(context.cacheDir.toPath(), "wf-fault-").toFile()
        sentinel.writeText("synthetic")
        open()
    }

    private suspend fun open() {
        index = FileIndex(context, databaseName)
        index.setRoots(setOf(root))
    }

    @After fun cleanup() {
        if (::index.isInitialized) index.close()
        context.deleteDatabase(databaseName)
        if (::sandbox.isInitialized && sandbox.parentFile == context.cacheDir &&
            sandbox.name.startsWith("wf-fault-")
        ) {
            Files.deleteIfExists(sentinel.toPath())
            Files.deleteIfExists(sandbox.toPath())
        }
    }

    private suspend fun seed() {
        val batch = index.begin(root, full = true)
        index.upsert(batch, listOf(document))
        index.finishDirectory(batch, root)
        index.finish(batch, success = true)
        assertTrue(index.isReady(root))
        assertEquals(document.path, index.search("bysj", Sort.NAME, 1).single().path)
    }

    private suspend fun changeSchema(block: (SQLiteDatabase) -> Unit) {
        index.close()
        IndexDatabase(context, databaseName).use { helper -> block(helper.writableDatabase) }
        open()
    }

    private suspend fun aborting(marker: String, operation: suspend () -> Unit) {
        try {
            operation()
        } catch (failure: SQLiteException) {
            assertTrue("Expected the injected trigger failure", marker in failure.message.orEmpty())
            return
        }
        throw AssertionError("The fault trigger never ran")
    }

    @Test fun failedSecondInsertRollsBackBothMetadataAndPostings() = runBlocking<Unit> {
        changeSchema { raw ->
            raw.execSQL(
                """CREATE TRIGGER fail_second BEFORE INSERT ON files WHEN NEW.name='fail.pdf'
                   BEGIN SELECT RAISE(ABORT,'synthetic-insert'); END;"""
            )
        }
        val scan = index.begin(root, full = true)
        aborting("synthetic-insert") { index.upsert(scan, listOf(document, entry("fail.pdf"))) }
        index.finish(scan, success = false)
        assertNull(index.get(document.path))
        assertEquals(0L, index.stats().count)
        assertFalse(index.isReady(root))
        changeSchema { raw ->
            raw.rawQuery("SELECT COUNT(*) FROM grams", null).use {
                assertTrue(it.moveToFirst())
                assertEquals(0L, it.getLong(0))
            }
            raw.execSQL("DROP TRIGGER fail_second")
        }
        seed()
        assertEquals(1L, index.stats().count)
        assertEquals("synthetic", sentinel.readText())
    }

    @Test fun deleteFailureAndRestartCannotInvalidateACommittedBaseline() = runBlocking<Unit> {
        seed()
        val before = index.get(document.path)!!
        changeSchema { raw ->
            raw.execSQL(
                """CREATE TRIGGER fail_prune BEFORE DELETE ON files
                   BEGIN SELECT RAISE(ABORT,'synthetic-prune'); END;"""
            )
        }
        val scan = index.begin(root, full = false)
        index.finishDirectory(scan, root)
        aborting("synthetic-prune") { index.finish(scan, success = true) }
        assertEquals(before, index.get(before.path))
        changeSchema { raw -> raw.execSQL("DROP TRIGGER fail_prune") }
        val recovery = index.begin(root, full = false)
        index.finish(scan, success = true)
        index.finish(recovery, success = false)
        assertTrue(index.isReady(root))
        assertEquals(before.id, index.search("毕业", Sort.NAME, 20).single().id)
        assertEquals("synthetic", sentinel.readText())
    }

    @Test fun losingAccessDuringPruneHidesAllResultsButPreservesTheVolume() = runBlocking<Unit> {
        seed()
        index.remember("bysj")
        val before = index.get(document.path)!!
        val scan = index.begin(root, full = true)
        index.finishDirectory(scan, root)
        index.setRoots(emptySet())
        index.finish(scan, success = true)
        assertTrue(index.search("", Sort.NAME, 5, showHidden = true).isEmpty())
        assertTrue(index.lookup(listOf(document.path)).isEmpty())
        assertTrue(index.children(root, Sort.SIZE, 10).isEmpty())
        assertTrue(index.history().isEmpty())
        assertEquals(0L, index.stats().count)
        assertFalse(index.isReady(root))
        index.setRoots(setOf(root))
        assertTrue(index.isReady(root))
        assertEquals(before, index.get(before.path))
        assertEquals(listOf("bysj"), index.history())
        assertEquals("synthetic", sentinel.readText())
    }

    @Test fun manualRebuildRestoresMissingSearchPostingsWithoutTouchingAFile() = runBlocking<Unit> {
        seed()
        val old = index.get(document.path)!!
        changeSchema { raw -> raw.execSQL("DELETE FROM grams WHERE docid=?", arrayOf(old.id)) }
        assertNotNull(index.get(document.path))
        index.reset(root)
        assertFalse(index.isReady(root))
        assertNull(index.get(document.path))
        seed()
        assertEquals(document.path, index.search("毕业设计", Sort.NEWEST, 20).single().path)
        assertEquals("synthetic", sentinel.readText())
    }

    @Test fun unreadablePrivateDatabaseIsRebuiltWithinItsOwnBoundary() = runBlocking<Unit> {
        seed()
        index.close()
        assertTrue(context.deleteDatabase(databaseName))
        val file = context.getDatabasePath(databaseName)
        file.writeBytes(ByteArray(8192) { (it * 31 + 7).toByte() })
        open()
        assertFalse(index.isReady(root))
        assertEquals(0L, index.stats().count)
        seed()
        assertEquals("synthetic", sentinel.readText())
    }

    @Test fun nativePageCapProducesFullWithoutFillingTheHostDisk() = runBlocking<Unit> {
        seed()
        val before = index.get(document.path)!!
        index.close()
        val coroutineJob = currentCoroutineContext().job
        IndexDatabase(context, databaseName).use { helper ->
            val raw = helper.writableDatabase
            val pinyin = Pinyin(context.assets.open("pinyin.txt").bufferedReader())
            val writer = IndexWriter(raw, Grants(listOf(root)), helper.fts, coroutineJob) { pinyin }
            val scan = writer.start(root, full = false)
            val prefix = ("x".repeat(100) + "/").repeat(24)
            val batch = List(256) { entry(prefix + "长路径_" + it + ".pdf") }
            var full = false
            raw.beginTransactionNonExclusive()
            try {
                val pages = raw.rawQuery("PRAGMA page_count", null).use {
                    assertTrue(it.moveToFirst())
                    it.getLong(0)
                }
                val cap = pages * raw.pageSize
                assertEquals(cap, raw.setMaximumSize(cap))
                try {
                    writer.save(scan, batch)
                } catch (_: SQLiteFullException) {
                    full = true
                }
            } finally {
                try {
                    raw.endTransaction()
                } catch (end: SQLiteException) {
                    // SQLITE_FULL may roll back internally before the framework requests rollback.
                    if (!full || !end.message.orEmpty().contains("no transaction is active")) throw end
                }
            }
            assertTrue("The native SQLite page cap must raise SQLITE_FULL", full)
            raw.rawQuery("PRAGMA quick_check", null).use {
                assertTrue(it.moveToFirst())
                assertEquals("ok", it.getString(0))
            }
        }
        open()
        assertEquals(1L, index.stats().count)
        assertEquals(before, index.get(before.path))
        assertEquals("synthetic", sentinel.readText())
        seed()
    }
}
