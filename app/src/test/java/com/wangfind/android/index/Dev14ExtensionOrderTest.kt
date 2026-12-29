package com.wangfind.android.index

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Sort
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class Dev14ExtensionOrderTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val database = "extension-order-${UUID.randomUUID()}.db"
    private val primary = "/wf-extension/1"
    private val card = "/wf-extension/10"
    private lateinit var index: FileIndex

    @Before fun open() = runBlocking {
        index = FileIndex(context, database)
        index.setRoots(setOf(primary, card))
    }

    @After fun close() {
        if (::index.isInitialized) index.close()
        context.deleteDatabase(database)
    }

    private fun row(i: Int, name: String): Entry {
        val root = if (i % 2 == 0) primary else card
        return Entry(
            path = "$root/d$i/$name", name = name, root = root,
            ext = name.substringAfterLast('.').lowercase(Locale.ROOT), size = i.toLong(),
            modified = 1_700_000_000_000L + i, source = if (i % 5 == 0) "下载" else "微信"
        )
    }

    /** Independent oracle. The names use only ASCII and Chinese, so only ASCII case folds. */
    private suspend fun load(rows: List<Entry>): List<Entry> {
        val inserted = ArrayList<Entry>()
        for ((root, entries) in rows.groupBy { it.root }) {
            val batch = index.begin(root, true)
            index.upsert(batch, entries)
            index.finish(batch, true)
            entries.forEach { inserted.add(it.copy(id = inserted.size + 1L)) }
        }
        return inserted.sortedWith(compareBy<Entry> { it.name.lowercase(Locale.ROOT) }.thenBy { it.id })
    }

    private suspend fun page(
        query: String, expected: List<Entry>, offset: Int, hidden: Boolean = false, source: String = ""
    ): List<Entry> {
        val result = index.search(query, Sort.NAME, 72, offset, showHidden = hidden, source = source)
        assertEquals("$query offset=$offset", expected.drop(offset).take(72).map { it.id to it.path },
            result.map { it.id to it.path })
        return result
    }

    @Test fun denseNameOrderSurvivesTiesDeepOffsetsAndRootRevocation() = runBlocking<Unit> {
        val sorted = load(List(4800) { i ->
            val group = (i / 8).toString().padStart(4, '0')
            val name = if (i % 4 < 2) "$group-方案A.PDF" else "$group-方案a.pdf"
            row(i, name).copy(dir = i % 149 == 0, hidden = i % 29 == 0, pending = i % 31 == 0)
        })
        val visible = sorted.filterNot { it.dir || it.pending || it.hidden }
        assertTrue(visible.size > 4096)
        // Offset + page size crosses the bounded prefix at 4024/4025.
        for (offset in listOf(0, 72, 4024, 4025, 4096, visible.size - 7, visible.size, Int.MAX_VALUE)) {
            page("ext:pdf", visible, offset)
        }
        page("ext:PDF size:>=0", visible, 72)
        index.setRoots(setOf(primary))
        val allowed = visible.filter { it.root == primary }
        page("后缀：.PDF", allowed, 0)
        page("ext:pdf", allowed, 72)
        index.setRoots(emptySet())
        page("ext:pdf", emptyList(), 0)
    }

    @Test fun shortNamePrefixMustRefillFromTheSparseTailWithoutRepeats() = runBlocking<Unit> {
        // Exactly 64 hits in the first 512 ordered rows. The first and second
        // pages both need matches beyond their respective 512/864-row prefixes.
        val sorted = load(List(1328) { i ->
            val ext = if (i < 64 || i >= 1120) "pdf" else "txt"
            row(i, "${i.toString().padStart(4, '0')}-资料.$ext")
        })
        val expected = sorted.filter { it.ext == "pdf" }
        assertEquals(64, sorted.take(512).count { it.ext == "pdf" })
        val seen = mutableListOf<Long>()
        for (offset in 0..expected.size step 72) {
            seen.addAll(page("ext:pdf", expected, offset).map { it.id })
        }
        assertEquals(expected.map { it.id }, seen)
        page("ext:pdf", expected, expected.size)
        page("ext:zip", emptyList(), 0)
    }

    @Test fun mixedExtensionAndSizeFiltersApplyBeforePagination() = runBlocking<Unit> {
        val sorted = load(List(1152) { i ->
            val ext = listOf("TXT", "pdf", "DoCx")[i % 3]
            val title = if (i % 7 == 0) "论文" else "毕业设计"
            row(i, "$title-${i % 11}.$ext").copy(hidden = i % 17 == 0, pending = i % 19 == 0)
        })
        val allowed = sorted.filter {
            it.ext in setOf("pdf", "docx") && it.size in 128L until 1024L && !it.pending && it.source == "微信"
        }
        val named = allowed.filter { !it.hidden && it.name.startsWith("毕业设计") }
        assertTrue(named.size > 144)
        for (offset in listOf(0, 72, named.size - 4, named.size)) {
            page("毕业设计 ext:PDF,docx size:>=128B size:<1024B", named, offset, source = "微信")
            page("后缀：.PDF，DocX 大小:>=128B size:<1024B", allowed, offset, hidden = true, source = "微信")
        }
    }
}
