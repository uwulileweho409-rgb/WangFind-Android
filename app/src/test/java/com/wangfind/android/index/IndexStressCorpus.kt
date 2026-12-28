package com.wangfind.android.index

import com.wangfind.android.model.Entry
import com.wangfind.android.model.Sort
import java.time.LocalDate
import java.time.ZoneId

/** Deliberately adversarial metadata only. No real file is opened or created by this corpus. */
internal class IndexStressCorpus(val n: Int) {
    val root = "/wf-stress"
    val flat = "$root/Flat"
    val flatCount = minOf(100_000, n)
    val page = 60

    // Local noon avoids ambiguous times around a DST change. Each acquisition group is tied.
    private val zone = ZoneId.systemDefault()
    private fun at(month: Int, day: Int) =
        LocalDate.of(2024, month, day).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
    private val events = LongArray(4) { at(4, it + 1) }
    private val modified = LongArray(31) { at(3, it + 1) }
    private val discovery = at(4, 6)
    private val bound = 100L * 1024 * 1024
    private fun padded(i: Int) = i.toString().padStart(6, '0')

    enum class Pass { INSERT, RECHECK, EDIT, FLAT }

    fun row(i: Int, pass: Pass): Entry {
        val isFlat = pass == Pass.FLAT
        val name = if (isFlat) "资料_${padded(i)}.pdf" else "毕业设计.pdf"
        val parent = if (isFlat) flat else "$root/档案/${padded(i)}"
        val size = when {
            isFlat -> i.toLong()
            i % 2048 == 0 -> bound + 1
            i % 2 == 0 -> bound
            else -> bound - 1
        }
        return Entry(
            path = "$parent/$name", name = name, root = root, ext = "pdf", mime = "application/pdf",
            size = size, kind = "文档", identity = if (isFlat) "f:$i" else "d:$i",
            added = if (isFlat) events[0] else events[i / (n / 4)],
            modified = modified[i % 31] + if (pass == Pass.EDIT) 5000L else 0L,
            seen = discovery, confirmed = discovery + 10_000L * pass.ordinal
        )
    }

    data class Probe(
        val label: String, val query: String, val ids: List<Long>,
        val sort: Sort = Sort.NEWEST, val offset: Int = 0, val cold: Boolean = false
    )

    // These oracles use the generator's integer sequence, independent of SQL and the parser.
    private fun matches(offset: Int = 0, include: (Int) -> Boolean = { true }): List<Long> =
        (n - 1 downTo 0).asSequence().filter(include).drop(offset).take(page).map { it + 1L }.toList()

    val head = matches()
    val terms = buildList {
        add(Probe("one_han", "业", head, cold = true))
        add(Probe("two_han", "业设", head))
        add(Probe("initials", "bysj", head, cold = true))
        add(Probe("full_pinyin", "biyesheji", head))
        add(Probe("size_equal", "size:=100MB", matches { it % 2 == 0 && it % 2048 != 0 }))
        val rare = matches { it % 2048 == 0 }
        add(Probe("size_rare", "size:>100MB", rare, cold = true))
        add(Probe("one_han_and_size", "业 size:>100MB", rare))
        add(Probe("date_added", "date:2024-04-02", matches { it / (n / 4) == 1 }, cold = true))
        add(Probe("date_modified", "dm:2024-03-17", matches { it % 31 == 16 }))
        add(Probe("path_one", "path:/档案/${padded(n / 3)}/", listOf(n / 3 + 1L)))
        add(Probe("all_same_type", "毕业设计", (1L..page.toLong()).toList(), Sort.TYPE))
        if (n >= 8192) {
            val before = 4096 - page
            add(Probe("prefix_edge", "bysj", matches(before), offset = before))
            add(Probe("prefix_plus_one", "bysj", matches(before + 1), offset = before + 1))
        }
    }

    val directory = buildList {
        val first = List(page) { n + 1L + it }
        val last = List(page) { n.toLong() + flatCount - page + it + 1 }
        add(Probe("dir_name_first", "", first, Sort.NAME))
        add(Probe("dir_name_last", "", last, Sort.NAME, flatCount - page))
        add(Probe("dir_newest_first", "", last.asReversed()))
        add(Probe("dir_size_first", "", last.asReversed(), Sort.SIZE))
    }

    suspend fun checkPage(index: FileIndex, probe: Probe): Long {
        val start = System.nanoTime()
        val rows = if (probe.query.isEmpty()) {
            index.children(flat, probe.sort, page, probe.offset)
        } else {
            index.search(probe.query, probe.sort, page, probe.offset)
        }
        val elapsed = System.nanoTime() - start
        check(rows.map { it.id } == probe.ids) { "Incorrect ordering or membership in ${probe.label}" }
        check(rows.all { !it.pending && !it.hidden && it.root == root })
        return elapsed
    }
}
