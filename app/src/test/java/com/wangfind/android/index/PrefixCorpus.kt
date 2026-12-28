package com.wangfind.android.index

import com.wangfind.android.model.Entry
import com.wangfind.android.model.Sort

/** The two synthetic roots have a common string prefix but are separate grants. */
private const val PRIMARY = "/wf-prefix/1"
private const val CARD = "/wf-prefix/10"
private const val EPOCH = 1_700_000_000_000L
internal val prefixRoots = setOf(PRIMARY, CARD)

internal data class PrefixCase(
    val label: String,
    val query: String,
    // The fixture knows the literal name corresponding to each alias. Do not use
    // SearchQuery, Pinyin, the SQL collation or search results as the oracle.
    val literal: String = query,
    val sort: Sort = Sort.NEWEST,
    val offset: Int = 0,
    val limit: Int = 73,
    val roots: Set<String> = prefixRoots,
    val source: String = "",
    val from: Long = 0,
    val until: Long = Long.MAX_VALUE,
    val hidden: Boolean = false
) {
    val needed = limit + offset
    val original = if (sort == Sort.TYPE) 0 else (needed * 6).coerceIn(512, 4096)
    val candidate = if (original != 0 && offset == 0) (needed * 2).coerceIn(128, 4096) else original

    fun matches(row: Entry): Boolean = row.root in roots && !row.pending && (hidden || !row.hidden) &&
        row.added >= from && row.added < until && (source.isEmpty() || row.source == source) &&
        literal in row.name

    suspend fun search(index: FileIndex) = index.search(query, sort, limit, offset, from = from,
        until = until, source = source, showHidden = hidden)
}

internal class PrefixPlan(val case: PrefixCase, sorted: List<Entry>) {
    val page = sorted.asSequence().filter(case::matches).drop(case.offset).take(case.limit)
        .map { it.copy(baseline = true, baselineTime = it.added) }.toList()
    val originalHits = sorted.take(case.original).count(case::matches)
    val candidateHits = sorted.take(case.candidate).count(case::matches)

    fun needsFts(dot: Boolean) = (if (dot) candidateHits else originalHits) < case.needed

    init {
        when (case.label) {
            "empty" -> check(page.isEmpty())
            "short_card_source" -> check(page.size in 1 until case.limit)
            "dense" -> check(!needsFts(false) && !needsFts(true))
            "medium", "one_volume", "one_source" -> check(!needsFts(false) && needsFts(true))
            "cancel" -> check(needsFts(false) && needsFts(true) && page.size == case.limit)
        }
    }
}

internal class PrefixCorpus(private val n: Int) {
    private val half = n / 2
    private val cases = listOf(
        PrefixCase("dense", "资料"),
        PrefixCase("medium", "合同"),
        PrefixCase("one_volume", "资料", roots = setOf(PRIMARY)),
        PrefixCase("one_source", "资料", source = "微信"),
        PrefixCase("one_han", "业"),
        PrefixCase("two_han", "业设"),
        PrefixCase("phrase", "毕业设计"),
        PrefixCase("full", "biyesheji", "毕业设计"),
        PrefixCase("initials", "bysj", "毕业设计"),
        PrefixCase("polyphonic", "chongqingyinhang", "重庆银行", Sort.NAME),
        PrefixCase("poly_initials", "cqyh", "重庆银行", Sort.SIZE),
        PrefixCase("fuzzy", "~毕计", "毕业设计", Sort.MODIFIED),
        PrefixCase("short_card_source", "毕业设计", roots = setOf(CARD), source = "微信",
            from = EPOCH + half - 1024, until = EPOCH + half - 64),
        PrefixCase("hidden_primary", "bysj", "毕业设计", Sort.MODIFIED, roots = setOf(PRIMARY),
            hidden = true),
        PrefixCase("type_control", "bysj", "毕业设计", Sort.TYPE),
        PrefixCase("empty", "无此文件"),
        PrefixCase("sixty", "bysj", "毕业设计", limit = 60),
        // MainModel requests 72+1 and advances by 72. Also cover the branch's offsets.
        PrefixCase("next_dense", "资料", offset = 72),
        PrefixCase("next_sparse", "bysj", "毕业设计", offset = 72),
        PrefixCase("offset73", "资料", offset = 73),
        PrefixCase("offset146", "资料", offset = 146),
        PrefixCase("cancel", "资料", until = EPOCH + half / 2)
    )

    private fun row(i: Int): Entry {
        // Insert by volume, interleave chronologically. Each timestamp is tied
        // across roots, with the card record inserted last and therefore first.
        val root = if (i < half) PRIMARY else CARD
        val rank = (i % half) * 2 + i / half
        val name = buildString {
            append(if (rank % 8 == 1 || rank % 8 == 6) "合同" else "资料")
            if (rank % 127 == 3) append("毕业设计")
            if (rank % 131 == 8) append("重庆银行")
            append(".pdf")
        }
        return Entry(
            "$root/$i/$name", name, root = root, id = i + 1L, kind = "文档", ext = "pdf",
            source = if (rank % 3 == 0) "微信" else "浏览器",
            added = EPOCH + rank / 2, seen = EPOCH + n, confirmed = EPOCH + n + 1,
            modified = EPOCH - 1000 + rank % 41, size = (rank * 1777L % n) / 7,
            pending = rank % 103 == 0, hidden = rank % 71 == 0
        )
    }

    /** Release the full Kotlin enumeration before timing. Only expected pages survive. */
    suspend fun prepare(index: FileIndex): List<PrefixPlan> {
        index.setRoots(prefixRoots)
        val rows = MutableList(n, ::row)
        for (base in listOf(0, half)) {
            val scan = index.begin(rows[base].root, full = true)
            for (start in base until base + half step 192) {
                index.upsert(scan, rows.subList(start, minOf(base + half, start + 192)))
            }
            index.finish(scan, true)
        }
        check(index.stats().count == rows.count { !it.pending && !it.hidden }.toLong())
        index.maintenance()
        val plans = mutableListOf<PrefixPlan>()
        for ((sort, queries) in cases.groupBy { it.sort }) {
            // One kind, one extension, identical ASCII case and BMP Han only.
            rows.sortWith(when (sort) {
                Sort.NEWEST -> compareByDescending<Entry> { it.added }.thenByDescending { it.id }
                Sort.MODIFIED -> compareByDescending<Entry> { it.modified }.thenByDescending { it.id }
                Sort.SIZE -> compareByDescending<Entry> { it.size }.thenByDescending { it.id }
                Sort.NAME, Sort.TYPE -> compareBy<Entry> { it.name }.thenBy { it.id }
            })
            for (query in queries) plans.add(PrefixPlan(query, rows))
        }
        return plans
    }
}
