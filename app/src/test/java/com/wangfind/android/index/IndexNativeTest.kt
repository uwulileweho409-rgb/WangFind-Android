package com.wangfind.android.index

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Sort
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** Run the real FileIndex and Android native SQLite on a host without an emulator. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class IndexNativeTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val name = "native-index-${UUID.randomUUID()}.db"
    private lateinit var db: FileIndex
    private lateinit var sandbox: File
    private val root get() = sandbox.absolutePath

    @Before fun prepare() = runBlocking {
        sandbox = Files.createTempDirectory(context.cacheDir.toPath(), "wf-native-").toFile()
        open()
    }

    private suspend fun open() {
        db = FileIndex(context, name)
        db.setRoots(setOf(root))
    }

    @After fun cleanup() {
        if (::db.isInitialized) db.close()
        context.deleteDatabase(name)
        if (::sandbox.isInitialized && sandbox.parentFile == context.cacheDir &&
            sandbox.name.startsWith("wf-native-")
        ) sandbox.deleteRecursively()
    }

    private fun doc(name: String, identity: String = "", size: Long = 0) = Entry(
        path = "$root/$name", name = name.substringAfterLast('/'), ext = name.substringAfterLast('.', ""),
        size = size, modified = 50, identity = identity, kind = "文档", root = root
    )

    private suspend fun replace(vararg rows: Entry) {
        val scan = db.begin(root, true)
        db.upsert(scan, rows.toList())
        db.finishDirectory(scan, root)
        db.finish(scan, true)
    }

    @Test fun nativeSearchIsCompleteAndCancellable() = runBlocking {
        val now = System.currentTimeMillis()
        val a = doc("毕业设计.pdf", "a", 104857600L)
        val b = doc("概率论与数理统计.PDF", "b", 104857601L)
        val c = doc("重庆银行.zip", "c").copy(source = "微信")
        val hidden = doc(".pdf").copy(hidden = true)
        val pending = doc("尚未完成.pdf", "d").copy(pending = true, seen = now)
        replace(a, b, c, hidden, pending)
        assertTrue(db.isReady(root))
        assertEquals(a.path, db.search("bysj", Sort.NAME, 5).single().path)
        val page = db.search("bysj", Sort.NAME, 5)
        val hint = db.matchHints("bysj", page).getValue(a.path)
        assertEquals(listOf(0..3), hint.nameRanges)
        assertEquals("拼音首字母", hint.reason)
        assertTrue(db.matchHints("size:>0", page).isEmpty())
        assertTrue(db.search("~计b", Sort.NAME, 5).isEmpty())
        assertEquals(a.path, db.search("biyesheji", Sort.NAME, 5).single().path)
        assertEquals(b.path, db.search("~概率统计", Sort.NAME, 5).single().path)
        assertEquals(b.path, db.search("概率 type:doc size:>100MB", Sort.NEWEST, 5).single().path)
        assertEquals(c.path, db.search("cqyh", Sort.NAME, 5).single().path)
        assertEquals(c.path, db.search("微信 zip", Sort.NAME, 5).single().path)
        assertEquals(b.path, db.search("ext:pdf", Sort.SIZE, 1).single().path)
        assertEquals(a.path, db.search("ext:pdf", Sort.SIZE, 1, 1).single().path)
        assertTrue(db.search("", Sort.NEWEST, 10, inbox = true, from = now).isEmpty())
        replace(a, b, c, hidden, pending.copy(pending = false))
        val ready = db.search("", Sort.NEWEST, 10, inbox = true, from = now).single()
        assertFalse(ready.baseline)
        assertEquals(now, ready.seen)
        assertEquals(4L, db.stats().count)
        val old = launch {
            repeat(1000) { db.search("概率", Sort.NEWEST, 10) }
        }
        yield()
        old.cancelAndJoin()
        assertTrue(old.isCancelled)
        assertTrue(db.search("missing", Sort.NEWEST, 10).isEmpty())
        db.maintenance()
    }

    @Test fun cancelledOrReplacedScanCannotRemoveUnreadableChildren() = runBlocking {
        val row = doc("不应被删除.pdf", "a")
        File(row.path).writeText("keep")
        replace(row)
        val id = db.get(row.path)!!.id
        val pending = db.begin(root, false)
        db.finishDirectory(pending, root)
        db.close()
        open()
        val fresh = db.begin(root, false)
        db.finish(pending, true)
        db.finishDirectory(fresh, root)
        db.finish(fresh, false)
        assertEquals(id, db.get(row.path)!!.id)
        val denied = db.begin(root, false)
        db.finish(denied, true) // unreadable volume, no completed enumeration
        assertEquals(id, db.get(row.path)!!.id)
        db.setRoots(emptySet())
        assertTrue(db.search("pdf", Sort.SIZE, 50).isEmpty())
        assertNull(db.get(row.path))
        db.setRoots(setOf(root))
        assertNotNull(db.get(row.path))
        db.reset(root)
        assertFalse(db.isReady(root))
        assertNull(db.get(row.path))
        assertEquals("keep", File(row.path).readText())
    }

    @Test fun movesRemainDistinctFromCopiesAndReplacements() = runBlocking {
        val first = doc("一.txt", "v:1", 1)
        val second = doc("二.txt", "v:1", 1)
        val copy = doc("副本.txt", "v:2", 1)
        File(first.path).writeText("x")
        replace(first)
        val id = db.get(first.path)!!.id
        Files.move(File(first.path).toPath(), File(second.path).toPath())
        replace(second, copy)
        assertNull(db.get(first.path))
        assertEquals(id, db.get(second.path)!!.id)
        val copyId = db.get(copy.path)!!.id
        assertNotEquals(id, copyId)
        assertFalse(db.get(copy.path)!!.baseline)
        replace(copy)
        assertNull(db.get(second.path))
        val last = doc("三.txt", "v:1", 1)
        replace(copy.copy(identity = "v:3"), last)
        assertEquals(id, db.get(last.path)!!.id)
        assertNotEquals(copyId, db.get(copy.path)!!.id)
        assertEquals(2, db.duplicateCandidates().size)
        assertTrue(db.search("一", Sort.NAME, 10).isEmpty())
        assertEquals(last.path, db.search("三", Sort.NAME, 10).single().path)
    }

    @Test fun escapedSubtreesAndCrossVolumeRelocation() = runBlocking {
        val folder = doc("🗂_%").copy(dir = true)
        val leaf = doc("🗂_%/记录.pdf", "v:4", 17)
        val sibling = doc("🗂_11/记录.pdf", "v:5", 20)
        replace(folder, leaf, sibling)
        val id = db.get(leaf.path)!!.id
        val usb = root + "-other"
        db.setRoots(setOf(root, usb))
        val dest = "$usb/重命名"
        db.relocate(folder.path, dest, usb)
        assertNull(db.get(leaf.path))
        assertEquals(id, db.children(dest, Sort.NAME, 20).single().id)
        assertEquals(2, db.largestFolders().size)
        db.forget(dest)
        assertEquals(20L, db.largestFolders().single().bytes)
        assertEquals(sibling.path, db.search("记录", Sort.NAME, 10).single().path)
    }

    @Test fun orderedPrefixAndCompleteFallbackAgreeWithExhaustivePages() = runBlocking {
        val rows = List(5600) { i ->
            val code = i.toString().padStart(5, '0')
            val stem = if (i == 10 || i == 25) "孤例报告" else "常用报告"
            doc("$stem-$code.pdf", "test:$i", (i % 129).toLong()).copy(
                modified = 1100L + i / 3, hidden = i % 13 == 0, pending = i % 17 == 0,
                source = if (i % 2 == 0) "微信" else "下载"
            )
        }
        val token = db.begin(root, true)
        db.upsert(token, rows)
        db.finishDirectory(token, root)
        db.finish(token, true)
        val visible = rows.withIndex().filter { !it.value.hidden && !it.value.pending }
        for (sort in listOf(Sort.NEWEST, Sort.MODIFIED, Sort.SIZE, Sort.NAME)) {
            val sorted = when (sort) {
                Sort.NAME -> visible.sortedBy { it.value.name }
                Sort.SIZE -> visible.sortedWith(compareByDescending<IndexedValue<Entry>> { it.value.size }
                    .thenByDescending { it.index })
                else -> visible.sortedWith(compareByDescending<IndexedValue<Entry>> { it.value.modified }
                    .thenByDescending { it.index })
            }
            for (offset in listOf(0, 47, 730, 4120, 5500)) {
                val expected = sorted.drop(offset).take(60).map { it.value.path }
                assertEquals("sort=$sort offset=$offset", expected,
                    db.search("报告", sort, 60, offset).map { it.path })
            }
            val scoped = sorted.filter { it.value.source == "微信" }.drop(5).take(40).map { it.value.path }
            assertEquals(scoped, db.search("报告", sort, 40, 5, source = "微信").map { it.path })
        }
        assertEquals(listOf(rows[25].path, rows[10].path),
            db.search("孤例", Sort.NEWEST, 60).map { it.path })
        assertEquals(rows[10].path, db.search("孤例", Sort.NEWEST, 1, 1).single().path)
        assertTrue(db.search("不存在", Sort.NEWEST, 60).isEmpty())
    }

    @Test fun longNumericNameUsesCompleteFtsFallbackWithOtherPredicatesAndOffsets() = runBlocking {
        val rows = List(5600) { i ->
            val serial = i.toString().padStart(6, '0')
            doc("researchreportfinalarchive-$serial.pdf", "serial:$i", 512L + i).copy(
                modified = 10L + i,
                hidden = i % 13 == 0,
                pending = i % 17 == 0
            )
        }
        val scan = db.begin(root, true)
        db.upsert(scan, rows)
        db.finishDirectory(scan, root)
        db.finish(scan, true)
        val target = rows[123] // Outside every initial newest-ordered probe.
        val needle = target.name.removeSuffix(".pdf")
        assertEquals(listOf(target.path), db.search(needle, Sort.NEWEST, 73).map { it.path })
        for (sort in Sort.entries) {
            val query = "$needle ext:pdf type:doc size:>512B path:researchreport"
            assertEquals(listOf(target.path), db.search(query, sort, 73).map { it.path })
            assertTrue(db.search(query, sort, 73, offset = 1).isEmpty())
        }
        assertTrue(db.search("researchreportfinalarchive-999999", Sort.NEWEST, 73).isEmpty())
        assertTrue(db.search(rows[13].name, Sort.NEWEST, 73).isEmpty())
        assertEquals(rows[13].path,
            db.search(rows[13].name, Sort.NEWEST, 73, showHidden = true).single().path)
        assertTrue(db.search(rows[17].name, Sort.NEWEST, 73).isEmpty())
    }

    @Test fun fullNumericPageWithStalePostingsKeepsTypeOrder() = runBlocking {
        checkNumericPages(Sort.TYPE)
    }

    @Test fun fullNumericPageWithStalePostingsKeepsSparseNewestOrder() = runBlocking {
        checkNumericPages(Sort.NEWEST)
    }

    private suspend fun checkNumericPages(sort: Sort) {
        val query = "researchreportfinalarchive-071431"
        val plan = SearchQuery.parse(query)
        assertTrue(plan.numericGrams)
        val matches = List(75) { i ->
            doc("folder-$i/$query.pdf", "hit:$i").copy(modified = 100L + i)
        }
        // Push all real matches out of the newest-first 512-row prefix.
        val unrelated = List(600) { i ->
            doc("unrelated-$i.txt", "other:$i").copy(modified = 2_000L + i)
        }
        replace(*(matches + unrelated).toTypedArray())
        val ids = listOf(matches.first(), matches.last()).map { checkNotNull(db.get(it.path)).id }
        IndexDatabase(context, name).use { helper ->
            val raw = helper.writableDatabase
            for (id in ids) {
                raw.execSQL("DELETE FROM grams WHERE docid=?", arrayOf(id))
                raw.execSQL("INSERT INTO grams(docid,tokens) VALUES(?,?)",
                    arrayOf(id, Grams.index("researchreportfinalarchive")))
            }
            // Two stale FTS rows leave exactly one full 73-result MATCH page.
            raw.rawQuery("SELECT COUNT(*) FROM grams WHERE grams MATCH ?", arrayOf(plan.match)).use {
                assertTrue(it.moveToFirst())
                assertEquals(73, it.getInt(0))
            }
        }
        val expected = (if (sort == Sort.NEWEST) matches.asReversed() else matches).map { it.path }
        val first = db.search(query, sort, 73).map { it.path }
        val second = db.search(query, sort, 73, offset = 72).map { it.path }
        val displayed = first.take(72) + second
        assertEquals(75, displayed.distinct().size)
        assertEquals(expected.take(73), first)
        assertEquals(expected.drop(72), second)
        assertEquals(expected, displayed)
        assertTrue(db.search(query, sort, 73, offset = 75).isEmpty())
        assertEquals(listOf(matches.first().path), db.search("$query path:folder-0/", sort, 73).map { it.path })
    }

    @Test fun shortNumericPageRecoversMissingDigitPostingsAndNoFtsLegacyMetadata() = runBlocking {
        val name = "复合金属氧化物电极实验记录（终稿）００１２３４.pdf"
        val first = doc("lab/$name", "lab")
        val second = doc("archive/$name", "archive")
        replace(first, second)
        val query = name.removeSuffix(".pdf")
        assertTrue(SearchQuery.parse(query).numericGrams)
        val expected = listOf(first.path, second.path)
        assertEquals(expected, db.search(query, Sort.TYPE, 73).map { it.path })
        val id = checkNotNull(db.get(second.path)).id
        IndexDatabase(context, this@IndexNativeTest.name).use { helper ->
            // Simulate a stale posting from a legacy/damaged derived index. The
            // exact files.search_key remains intact and must recover both rows.
            val raw = helper.writableDatabase
            raw.execSQL("DELETE FROM grams WHERE docid=?", arrayOf(id))
            raw.execSQL("INSERT INTO grams(docid,tokens) VALUES(?,?)",
                arrayOf(id, Grams.index("复合金属氧化物电极实验记录")))
        }
        assertEquals(expected, db.search(query, Sort.TYPE, 73).map { it.path })
        assertEquals(listOf(second.path), db.search(query, Sort.TYPE, 73, offset = 1).map { it.path })
        db.close()
        IndexDatabase(context, this@IndexNativeTest.name).use { helper ->
            helper.writableDatabase.execSQL("DROP TRIGGER remove_grams")
            helper.writableDatabase.execSQL("DROP TABLE grams")
        }
        open()
        assertEquals(expected, db.search(query, Sort.TYPE, 73).map { it.path })
    }

    @Test fun fullWidthPathsAndDirectoryVisibilityFollowMoves() = runBlocking {
        val top = doc(".hidden").copy(dir = true, hidden = true)
        val item = doc(".hidden/资料/论文（终稿）０３.pdf", "vol:8").copy(hidden = true)
        val nested = doc(".hidden/资料/.note", "vol:9").copy(hidden = true)
        replace(top, item, nested)
        assertTrue(db.search("论文", Sort.NAME, 8).isEmpty())
        db.relocate(top.path, "$root/WeChat", root)
        val visible = "$root/WeChat/资料/论文（终稿）０３.pdf"
        assertEquals(visible, db.search("/资料/论文（终稿）０３.pdf", Sort.NAME, 4).single().path)
        assertEquals("微信", db.search("path:论文（终稿）", Sort.NAME, 4).single().source)
        assertTrue(db.search("note", Sort.NAME, 4).isEmpty())
        db.relocate("$root/WeChat", "$root/cache", root)
        assertTrue(db.search("论文", Sort.NAME, 4, inbox = true).isEmpty())
        db.relocate("$root/cache", "$root/Download", root)
        val restored = db.search("论文", Sort.NAME, 4, inbox = true).single()
        assertEquals("下载", restored.source)
        db.relocate(restored.path, "$root/note.png", root)
        val image = db.get("$root/note.png")!!
        assertEquals("图片", image.kind)
        assertEquals("png", image.ext)
    }

    @Test fun migrateV1AndKeepResultsWhenFtsIsUnavailable() = runBlocking {
        db.close()
        val schema = IndexDatabase(context, name)
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { raw ->
            schema.install(raw, "schema-1")
            raw.execSQL(
                """INSERT INTO files(path,parent,root,name,dir,size,modified,mime,ext,kind,
                   source,evidence,confidence,added,seen,confirmed,identity,hidden,pending,
                   baseline,event_time,search_key,stamp) VALUES
                   (?,?,?,'a.pdf',0,7,99,'application/pdf','pdf','文档','未知','',0,0,101,
                    102,'',0,0,1,99,'a.pdf',1)""", arrayOf("$root/a.pdf", root, root)
            )
            raw.version = 1
        }
        schema.close()
        open()
        assertEquals(7L, db.search("a.pdf", Sort.NAME, 10).single().size)
        repeat(22) { db.remember("测试$it") }
        db.remember("测试3")
        assertEquals("测试3", db.history().first())
        assertEquals(20, db.history().distinct().size)
        db.clearHistory()
        assertTrue(db.history().isEmpty())
    }
}
