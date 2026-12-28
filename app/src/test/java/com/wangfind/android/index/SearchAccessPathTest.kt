package com.wangfind.android.index

import android.app.Application
import android.content.Context
import android.os.CancellationSignal
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Sort
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** Compare the exact ordered page with a full Kotlin enumeration independent of the SQL parser. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class SearchAccessPathTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val primary = "/wf-orders/1"
    private val card = "/wf-orders/10"
    private val total = 10_000

    // The final 512 and first 4,300 rows match 新稿, with a long gap in between.
    // A dense newest prefix cannot justify truncating the rest of the database.
    private fun row(i: Int): Entry {
        val volume = if (i < 9000) primary else card
        val key = if (i % 7 == 0) "附录" else "毕业设计"
        val marker = if (i < 4300 || i >= total - 512) "新稿" else "旧稿"
        val name = "$key$marker-${i % 5}.pdf"
        return Entry(
            "$volume/$i/$name", name, root = volume, ext = "pdf", kind = "文档",
            size = i * 1777L % total, modified = 1000L + i % 41, added = 10_000L + i / 13,
            seen = 20_000, confirmed = 21_000, hidden = i % 71 == 0, pending = i % 103 == 0,
            source = if (i % 2 == 0) "微信" else "未知"
        )
    }

    private fun order(sort: Sort): Comparator<Entry> = when (sort) {
        Sort.NEWEST -> compareByDescending<Entry> { it.added }.thenByDescending { it.id }
        Sort.MODIFIED -> compareByDescending<Entry> { it.modified }.thenByDescending { it.id }
        Sort.SIZE -> compareByDescending<Entry> { it.size }.thenByDescending { it.id }
        // The entire corpus has one kind and extension, and no case-folding ambiguities.
        Sort.NAME, Sort.TYPE -> compareBy<Entry> { it.name }.thenBy { it.id }
    }

    @Test fun deepAndSelectivePathsPreserveEveryFilterBeforePagination() = runBlocking<Unit> {
        val name = "orders-${UUID.randomUUID()}.db"
        val all = List(total, ::row)
        val oracle = all.mapIndexed { i, item -> item.copy(id = i + 1L) }
        val both = setOf(primary, card)
        try {
            FileIndex(context, name).use { index ->
                index.setRoots(both)
                for ((root, rows) in all.groupBy { it.root }) {
                    val batch = index.begin(root, true)
                    index.upsert(batch, rows)
                    index.finish(batch, true)
                }
                // All sizes from 0 through 9999 occur exactly once. Probe both sides of
                // the plan-selection boundary independent of grant and hidden filters.
                IndexDatabase(context, name).use { helper ->
                    val db = helper.readableDatabase
                    fun small(text: String) = db.smallSizeRange(
                        SearchQuery.parse(text).sizePredicates, CancellationSignal()
                    )
                    assertTrue(small("size:<4096"))
                    assertFalse(small("size:<4097"))
                    assertTrue(small("size:>=2500 size:<6596"))
                    assertFalse(small("size:>=2500 size:<6597"))
                    assertTrue(small("size:>9999"))
                    assertFalse(small("size:banana"))
                    assertTrue(db.densePrefix(Sort.NEWEST, "instr(search_key,?)>0", listOf("新稿"),
                        CancellationSignal()))
                    assertFalse(db.densePrefix(Sort.NEWEST, "instr(search_key,?)>0", listOf("旧稿"),
                        CancellationSignal()))
                }
                suspend fun verify(
                    text: String, offsets: List<Int>, roots: Set<String> = both, hidden: Boolean = false,
                    source: String = "", from: Long = 0, until: Long = Long.MAX_VALUE,
                    include: (Entry) -> Boolean
                ) {
                    index.setRoots(roots)
                    val eligible = oracle.filter {
                        it.root in roots && !it.pending && (hidden || !it.hidden) &&
                            (source.isEmpty() || source == it.source) && it.added >= from && it.added < until &&
                            include(it)
                    }
                    for (sort in Sort.entries) {
                        val sorted = eligible.sortedWith(order(sort))
                        for (offset in offsets) {
                            val expected = sorted.drop(offset).take(60).map(Entry::path)
                            val actual = index.search(text, sort, 60, offset, from = from, until = until,
                                source = source, showHidden = hidden)
                            assertEquals("$text $sort offset=$offset", expected, actual.map(Entry::path))
                            assertTrue(actual.all { it.root in roots && !it.pending && (hidden || !it.hidden) })
                        }
                    }
                }
                verify("bysj", listOf(0, 4036, 4037, 7600, 9990)) { it.name.startsWith("毕业设计") }
                verify("新稿", listOf(4037, 4620, 5000)) { "新稿" in it.name }
                verify("旧稿", listOf(4100), roots = setOf(primary)) { "旧稿" in it.name }
                verify("size:<4096", listOf(0, 3000, 4037)) { it.size < 4096 }
                verify("size:<4097", listOf(0, 3000, 4037), hidden = true) { it.size < 4097 }
                verify("size:>9976.2 size:<9999", listOf(0, 13, 40)) { it.size in 9977L..9998L }
                verify("bysj size:>=9990", listOf(0, 3), roots = setOf(primary)) {
                    it.size >= 9990 && it.name.startsWith("毕业设计")
                }
                verify("新稿 size:>=6500", listOf(0, 60, 400), roots = setOf(primary),
                    source = "微信", from = 10_020, until = 10_200) {
                    it.size >= 6500 && "新稿" in it.name
                }
                verify("size:>=0", listOf(4300), roots = setOf(primary), source = "微信") { true }
                verify("size:>9999", listOf(0), roots = setOf(card)) { false }
                verify("size:=0.5", listOf(0)) { false }
                index.setRoots(emptySet())
                assertTrue(index.search("bysj", Sort.NEWEST, 60, 4037).isEmpty())
                assertTrue(index.search("size:>9990", Sort.NEWEST, 60).isEmpty())
            }
        } finally {
            context.deleteDatabase(name)
        }
    }
}
