package com.wangfind.android.index

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Sort
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Every test owns a fresh private cache directory and a uniquely named database. */
class FileIndexTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "test-index-${UUID.randomUUID()}.db"
    private lateinit var temp: File
    private lateinit var index: FileIndex
    private val root get() = temp.absolutePath

    @Before fun before() = runBlocking {
        temp = Files.createTempDirectory(context.cacheDir.toPath(), "wf-index-").toFile()
        reopen()
    }

    @After fun after() {
        if (::index.isInitialized) index.close()
        context.deleteDatabase(name)
        if (::temp.isInitialized && temp.parentFile == context.cacheDir && temp.name.startsWith("wf-index-")) {
            temp.deleteRecursively()
        }
    }

    private suspend fun reopen() {
        index = FileIndex(context, name)
        index.setRoots(setOf(root))
    }

    private fun file(relative: String, identity: String = "", size: Long = 0): Entry {
        val file = File(temp, relative)
        return Entry(
            path = file.absolutePath, name = file.name, size = size,
            ext = file.extension, kind = "文档", identity = identity, modified = 100,
            root = root
        )
    }

    private suspend fun scan(entries: List<Entry>, full: Boolean = true) {
        val id = index.begin(root, full)
        index.upsert(id, entries)
        index.finishDirectory(id, root)
        index.finish(id, success = true)
    }

    @Test fun verifiesFtsAndMetadataBeforePaging() = runBlocking {
        val boundary = 100L * 1024 * 1024
        val thesis = file("毕业设计_%[1].PDF", "a", boundary)
        val math = file("概率论与数理统计.pdf", "b", boundary + 1)
        val hidden = file(".cache-secret.pdf").copy(hidden = true)
        val zero = file("空文件.txt", "c")
        val names = listOf(thesis, math, file("重庆银行.zip"), zero, hidden, file("A'B%_notes.txt"))
        scan(names)
        assertTrue(index.isReady(root))
        assertEquals(thesis.path, index.search("bysj", Sort.NAME, 20).single().path)
        assertEquals(thesis.path, index.search("biyesheji", Sort.NAME, 20).single().path)
        assertEquals(thesis.path, index.search("~毕计", Sort.NAME, 20).single().path)
        assertEquals(math.path, index.search("概", Sort.NAME, 20).single().path)
        assertEquals(math.path, index.search("概率 统计", Sort.NAME, 20).single().path)
        assertEquals(math.path, index.search("size:>100MB", Sort.SIZE, 20).single().path)
        assertEquals(2, index.search("ext:pdf", Sort.SIZE, 20).size)
        assertEquals(3, index.search("ext:pdf", Sort.SIZE, 20, showHidden = true).size)
        assertEquals(thesis.path, index.search("ext:pdf", Sort.SIZE, 1, offset = 1).single().path)
        assertEquals(1, index.search("cqyh", Sort.NAME, 10).size)
        assertEquals(1, index.search("cqyh ext:zip", Sort.NAME, 20).size)
        assertEquals(1, index.search("a'b%_", Sort.NAME, 20).size)
        assertEquals(1, index.search("path:毕业设计_%", Sort.NAME, 20).size)
        assertEquals(5, index.children(root, Sort.NAME, 20).size)
        assertEquals(6, index.children(root, Sort.NAME, 20, showHidden = true).size)
        assertEquals(0L, index.get(zero.path)!!.size)
        val first = index.get(thesis.path)!!.id
        scan(names)
        assertEquals(first, index.get(thesis.path)!!.id)
        assertEquals(5L, index.stats().count)
        index.maintenance()
    }

    @Test fun pendingAndBaselineAreDistinctFromTheModificationTime() = runBlocking {
        val now = System.currentTimeMillis()
        val history = file("旧文档.pdf", "a").copy(seen = now)
        val downloading = file("新文档.pdf", "b").copy(seen = now, pending = true)
        val folder = file("目录").copy(dir = true)
        val cache = file(".thumb.pdf").copy(hidden = true, added = now)
        scan(listOf(history, downloading, folder, cache))
        assertTrue(index.get(history.path)!!.baseline)
        assertTrue(index.search("", Sort.NEWEST, 40, inbox = true, from = now).isEmpty())
        assertTrue(index.lookup(listOf(downloading.path, cache.path)).getValue(downloading.path).pending)
        val zip = file("资料.zip", "c").copy(source = "微信", confidence = 85, added = now)
        val other = file("微信 zip.txt", "d").copy(added = now)
        scan(listOf(history, downloading.copy(pending = false), folder, cache, zip, other), false)
        val completed = index.search("今天 pdf", Sort.NEWEST, 40, inbox = true).single()
        assertEquals(downloading.path, completed.path)
        assertEquals(now, completed.seen)
        assertFalse(completed.baseline)
        assertEquals(zip.path, index.search("微信 zip", Sort.NEWEST, 10).single().path)
        assertEquals(3, index.search("", Sort.NEWEST, 20, inbox = true, from = now).size)
        assertEquals(1, index.search("", Sort.NEWEST, 20, inbox = true, source = "微信").size)
        assertEquals(history.path, index.search("", Sort.NEWEST, 20, inbox = true, until = now).single().path)
    }

    @Test fun pairsMovesAcrossScansWithoutTreatingACopyAsTheOriginal() = runBlocking {
        val original = file("old.txt", "vol:17", 1L).copy(source = "蓝牙", confidence = 70)
        File(original.path).writeText("x")
        scan(listOf(original))
        val before = index.get(original.path)!!
        val moved = file("new.txt", original.identity, 1L).copy(source = "下载", confidence = 60)
        Files.move(File(original.path).toPath(), File(moved.path).toPath())
        scan(listOf(moved), false)
        assertNull(index.get(original.path))
        val movedRow = index.get(moved.path)!!
        assertEquals(before.id, movedRow.id)
        assertEquals(before.seen, movedRow.seen)
        assertEquals("下载", movedRow.source)
        assertTrue(movedRow.baseline)
        val copy = file("copy.txt", "vol:18", 1L)
        Files.copy(File(moved.path).toPath(), File(copy.path).toPath())
        scan(listOf(moved, copy), false)
        assertNotEquals(before.id, index.get(copy.path)!!.id)
        assertFalse(index.get(copy.path)!!.baseline)
        val last = file("last.txt", original.identity, 1L)
        Files.move(File(moved.path).toPath(), File(last.path).toPath())
        scan(listOf(copy), false)
        assertNull(index.get(moved.path))
        scan(listOf(copy, last), false)
        assertEquals(before.id, index.get(last.path)!!.id)
        assertTrue(index.get(last.path)!!.baseline)
    }

    @Test fun incompleteListingsAndRestartDoNotPurgeTheIndexOrTheFile() = runBlocking {
        val e = file("survive.pdf", "v:1")
        File(e.path).writeText("synthetic")
        scan(listOf(e))
        var token = index.begin(root, false)
        index.finishDirectory(token, root)
        index.close() // Simulate an interrupted process at a durable scan boundary.
        reopen()
        assertNotNull(index.get(e.path))
        val next = index.begin(root, false)
        index.finish(token, true) // An old callback cannot finalize a newer generation.
        index.finishDirectory(next, root)
        index.finish(next, false)
        assertNotNull(index.get(e.path))
        token = index.begin(root, false)
        index.finish(token, true) // no successful listing, e.g. permission denied
        assertNotNull(index.get(e.path))
        index.setRoots(emptySet())
        assertNull(index.get(e.path))
        assertTrue(index.search("survive", Sort.NAME, 10).isEmpty())
        assertEquals(0L, index.stats().count)
        index.setRoots(setOf(root))
        assertNotNull(index.get(e.path))
        index.reset(root)
        assertFalse(index.isReady(root))
        assertNull(index.get(e.path))
        assertEquals("synthetic", File(e.path).readText())
    }

    @Test fun directoryMoveAndRemovalKeepSiblingsAndUnicodeBoundaries() = runBlocking {
        val d = file("🗂_%").copy(dir = true)
        val sibling = file("🗂_other").copy(dir = true)
        val first = file("🗂_%/a.pdf", "v:1", 10)
        val second = file("🗂_other/a.pdf", "v:2", 10)
        scan(listOf(d, sibling, first, second))
        val old = index.get(first.path)!!
        assertEquals(2, index.duplicateCandidates().size)
        assertEquals(2, index.largestFolders().size)
        val target = File(temp, "资料📂").path
        index.relocate(d.path, target, root)
        assertNull(index.get(first.path))
        assertEquals(old.id, index.children(target, Sort.SIZE, 10).single().id)
        index.forget(target)
        assertNotNull(index.get(second.path))
        assertEquals(1, index.search("ext:pdf", Sort.NAME, 10).size)
        assertEquals(10L, index.largestFolders().single().bytes)
        assertTrue(index.duplicateCandidates().isEmpty())
    }

    @Test fun historyAndMigrationPreserveIndexedRows() = runBlocking {
        val e = file("隔夜文档.pdf", "vol:1")
        scan(listOf(e))
        val id = index.get(e.path)!!.id
        index.close()
        // Reproduce the v1 schema by removing the v2 through v4 additions in this test DB.
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
            db.execSQL("DROP TABLE media_holds")
            db.execSQL("DROP INDEX by_media_pending")
            db.execSQL("DROP TABLE history")
            db.execSQL("DROP TABLE recent_moves")
            db.version = 1
        }
        reopen()
        assertEquals(id, index.search("隔夜", Sort.NAME, 1).single().id)
        repeat(28) { index.remember("查询$it") }
        index.remember("查询12")
        assertEquals("查询12", index.history().first())
        assertEquals(20, index.history().distinct().size)
        index.clearHistory()
        assertTrue(index.history().isEmpty())
    }

    @Test fun canRecoverFromAnInvalidPrivateDatabase() = runBlocking {
        val e = file("keep.txt", "vol:1")
        File(e.path).writeText("preserve")
        scan(listOf(e))
        index.close()
        context.deleteDatabase(name)
        context.getDatabasePath(name).writeBytes(ByteArray(16384) { 0x5a })
        reopen()
        assertFalse(index.isReady(root))
        scan(listOf(e))
        assertEquals(e.path, index.search("keep", Sort.NAME, 10).single().path)
        assertEquals("preserve", File(e.path).readText())
    }

    @Test fun lateMatchesBeyondCommonCandidateLimitsAreNotDropped() = runBlocking {
        val batch = index.begin(root, true)
        repeat(21) { page ->
            index.upsert(batch, List(200) { i -> file("报告_${page * 200 + i}.pdf") })
        }
        val last = file("报告_lastunique.pdf")
        index.upsert(batch, listOf(last))
        index.finishDirectory(batch, root)
        index.finish(batch, true)
        assertEquals(4201L, index.stats().count)
        assertEquals(last.path, index.search("报告 unique", Sort.NAME, 1).single().path)
    }
}
