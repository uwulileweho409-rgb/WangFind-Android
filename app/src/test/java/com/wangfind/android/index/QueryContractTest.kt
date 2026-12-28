package com.wangfind.android.index

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Sort
import java.math.BigDecimal
import java.text.Normalizer
import java.util.Locale
import java.util.UUID
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** Independent result oracles for the SQLite fast path and its full fallback. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class QueryContractTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val database = "query-contract-${UUID.randomUUID()}.db"
    private val primary = "/wf-qa/0"
    private val other = "/wf-qa/01"
    private lateinit var index: FileIndex

    @Before fun setup() = runBlocking {
        index = FileIndex(context, database)
        index.setRoots(setOf(primary, other))
    }

    @After fun cleanup() {
        if (::index.isInitialized) index.close()
        context.deleteDatabase(database)
    }

    private fun row(path: String, root: String = primary) = Entry(
        path = "$root/$path", name = path.substringAfterLast('/'), root = root, modified = 6000,
        size = 1337, kind = "文档", ext = "pdf"
    )

    private suspend fun add(rows: List<Entry>, root: String = primary) {
        val scan = index.begin(root, true)
        index.upsert(scan, rows)
        index.finish(scan, true)
    }

    @Test fun pastedAbsolutePathsKeepSpacesQuotesPunctuationAndLiteralOperatorNames() = runBlocking<Unit> {
        val original = row("课程 大学 资料/实验报告（终稿）.pdf")
        val sameName = row("课程 其他 资料/实验报告（终稿）.pdf")
        val quoted = row("a\"b.pdf")
        val plain = row("ab.pdf")
        val special = row("2026 ext:zip 附件/论文.pdf")
        val sibling = row("课程 大学 资料/实验报告（终稿）.pdf", other)
        add(listOf(original, sameName, quoted, plain, special))
        add(listOf(sibling), other)
        for (query in listOf(
            original.path,
            "${original.path} ext:pdf",
            "\"${original.path}\" type:doc",
            "path:\"$primary/课程 大学 资料\" 实验",
            "路径：\"$primary/课程 大学 资料\" ext:pdf"
        )) {
            val hit = index.search(query, Sort.NEWEST, 5).single()
            assertEquals(query, original.path, hit.path)
            val matched = index.matchHints(query, listOf(hit)).getValue(hit.path)
            assertTrue(matched.pathRanges.single().first == 0)
            assertTrue(matched.pathRanges.single().last >= original.path.lastIndexOf('/') - 1)
        }
        for (query in listOf("a\"b", "name:\"a\"\"b\"", quoted.path)) {
            assertEquals(query, quoted.path, index.search(query, Sort.NAME, 10).single().path)
        }
        assertEquals(special.path, index.search("\"${special.path}\" ext:pdf", Sort.NAME, 10).single().path)
        assertTrue(index.search("${original.path} ext:zip", Sort.NAME, 10).isEmpty())
        val overlapping = row("aaaa.pdf")
        val hints = index.matchHints("aaa", listOf(overlapping)).getValue(overlapping.path)
        assertEquals(listOf(0..3), hints.nameRanges)
    }

    @Test fun comparesWholeBytesAgainstExactDecimalBoundsEvenAboveDoublePrecision() = runBlocking<Unit> {
        val sizes = listOf(
            0L, 1L, 1023L, 1024L, 1025L, 104857599L, 104857600L, 104857601L,
            1_000_000_000L, 1_000_000_001L, 9007199254740992L, 9007199254740993L,
            Long.MAX_VALUE - 1, Long.MAX_VALUE
        )
        val rows = sizes.mapIndexed { i, bytes -> row("size-${i.toString().padStart(2, '0')}").copy(size = bytes) }
        add(rows + row("folder").copy(dir = true, size = 0))
        val bounds = listOf(
            "0" to "0", "0.00000001B" to "0.00000001", "1KiB" to "1024",
            "1.00000001KB" to "1024.00001024", "100MB" to "104857600",
            "1000000000.00000001B" to "1000000000.00000001",
            "9007199254740992.5B" to "9007199254740992.5",
            "9223372036854775807.00B" to "9223372036854775807",
            "9223372036854775808B" to "9223372036854775808"
        )
        for ((expression, exactBytes) in bounds) {
            val exact = BigDecimal(exactBytes)
            for (op in listOf("=", ">", "<", "<=", ">=")) {
                val query = "size:$op$expression"
                val expected = sizes.filter {
                    val comparison = BigDecimal.valueOf(it).compareTo(exact)
                    when (op) {
                        "=" -> comparison == 0
                        ">" -> comparison > 0
                        "<" -> comparison < 0
                        "<=" -> comparison <= 0
                        else -> comparison >= 0
                    }
                }
                assertEquals(query, expected, index.search(query, Sort.NAME, 60).map { it.size })
            }
        }
    }

    @Test fun tiedResultsStayInOrderAcrossAllPrefixesFallbackPagesAndSiblingRootRevocation() = runBlocking<Unit> {
        fun corpus(root: String) = List(2500) { n ->
            val label = if (n % 2 == 0) "Same.PDF" else "same.pdf"
            row("d$n/$label", root).copy(pending = n % 19 == 0, hidden = n % 23 == 0)
        }
        val left = corpus(primary)
        val right = corpus(other)
        add(left)
        add(right, other)
        val visible = (left + right).filterNot { it.hidden || it.pending }.map { it.path }
        assertTrue(visible.size > 4096)
        for (sort in Sort.entries) {
            val expected = when (sort) {
                Sort.NAME, Sort.TYPE -> visible
                Sort.NEWEST, Sort.MODIFIED, Sort.SIZE -> visible.asReversed()
            }
            val found = ArrayList<String>()
            while (found.size < expected.size) {
                val next = index.search("same", sort, 173, found.size)
                assertFalse("short page at $sort ${found.size}", next.isEmpty())
                found.addAll(next.map { it.path })
            }
            assertEquals(sort.toString(), expected, found)
            assertTrue(index.search("same", sort, 13, found.size).isEmpty())
        }
        val prior = index.search("same", Sort.NEWEST, 4)
        assertTrue(prior.all { it.root == other })
        index.setRoots(setOf("$primary/"))
        assertTrue(index.matchHints("same", prior).isEmpty())
        assertNull(index.get(prior.first().path))
        assertTrue(index.children("$other/d1", Sort.NAME, 8).isEmpty())
        assertTrue(index.search("path:$other/", Sort.NAME, 8).isEmpty())
        val onlyLeft = left.filterNot { it.hidden || it.pending }
        assertEquals(onlyLeft.asReversed().take(73).map { it.path },
            index.search("same", Sort.NEWEST, 73).map { it.path })
        assertEquals(onlyLeft.size.toLong(), index.stats().count)
    }

    @Test fun fuzzySearchMatchesAnIndependentCodePointSubsequenceInOneAliasOnly() = runBlocking<Unit> {
        fun normalized(s: String) = Normalizer.normalize(s, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        fun subsequence(text: String, query: IntArray): Boolean {
            var at = 0
            for (point in text.codePoints().toArray()) {
                if (point == query[at] && ++at == query.size) return true
            }
            return false
        }
        val variants = linkedMapOf(
            "毕业设计" to listOf("biyesheji", "bysj"),
            "重庆-银行" to listOf("chongqingyinhang", "cqyh"),
            "a!%_b" to emptyList(), "a!b" to emptyList(), "a_b" to emptyList(),
            "AＢｃ" to emptyList(), "e\u0301_a" to emptyList(), "a🙂b" to emptyList()
        )
        val alphabet = listOf("a", "B", "c", "_", "%", "!", "🙂", "𐐨", "é")
        val random = Random(142857)
        repeat(150) {
            val title = buildString { repeat(8) { append(alphabet.random(random)) } }
            variants[title] = emptyList()
        }
        add(variants.keys.map { row(it) })
        val probes = listOf(
            "毕计", "计b", "jib", "bjs", "cyh", "重银", "重庆yh", "a_%b", "!%_", "_",
            "%", "!", "!!", "a!b", "🙂b", "𐐨%", "éa", "abc", "___", "NoMatch9"
        )
        for (needle in probes) {
            val points = normalized(needle).codePoints().toArray()
            val expected = variants.filter { (title, aliases) ->
                (aliases + normalized(title)).any { subsequence(it, points) }
            }.keys
            val query = "~$needle"
            val page = index.search(query, Sort.NAME, 300)
            assertEquals(query, expected, page.map { it.name }.toSet())
            assertEquals(query, expected.size, page.size)
            val hints = index.matchHints(query, page)
            for (result in page) {
                val ranges = hints.getValue(result.path).nameRanges
                assertTrue(query, ranges.isNotEmpty())
                for (span in ranges) {
                    assertTrue(span.first >= 0 && span.last < result.name.length)
                    assertFalse(Character.isLowSurrogate(result.name[span.first]))
                    assertFalse(Character.isHighSurrogate(result.name[span.last]))
                }
            }
        }
    }
}
