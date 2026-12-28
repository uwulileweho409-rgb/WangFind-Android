package com.wangfind.android.index

import android.database.sqlite.SQLiteDatabase
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Sort
import kotlin.random.Random

internal const val PLAN_ROOT = "/wf-synthetic"
private const val CARD = "/wf-synthetic2"
private const val TIME = 1_700_000_000_000L
private const val SEEN = 1_800_000_000_000L

internal class SearchPlanCase(
    val name: String,
    val text: String,
    val expected: List<Entry>,
    val route: String? = "recent",
    val offset: Int = 0,
    val roots: Set<String> = setOf(PLAN_ROOT),
    val hidden: Boolean = false,
    val source: String = ""
) {
    suspend fun read(index: FileIndex) = index.search(
        text, Sort.NEWEST, 73, offset, showHidden = hidden, source = source
    )
}

/** Same 128-row distribution as syntheticIndexEntry, with deterministic observation clocks. */
internal class SearchPlanCorpus(val n: Int) {
    private fun row(i: Int): Entry {
        val (stem, ext) = when (i % 128) {
            0 -> "毕业设计" to "pdf"
            1 -> "概率论与数理统计" to "pdf"
            2 -> "重庆银行" to "zip"
            3 -> "Document" to "docx"
            else -> "资料" to listOf("pdf", "jpg", "txt", "mp4")[i % 4]
        }
        val name = "${stem}_${i.toString().padStart(6, '0')}.$ext"
        val kind = when (ext) {
            "jpg" -> "图片"
            "mp4" -> "视频"
            "zip" -> "压缩包"
            else -> "文档"
        }
        return Entry(
            "$PLAN_ROOT/Download/$name", name, root = PLAN_ROOT, ext = ext, kind = kind,
            mime = "application/octet-stream", identity = "v:$i", seen = SEEN, confirmed = SEEN,
            size = if (i % 9 == 0) 150L * 1024 * 1024 else 1024L * i % 104857600L,
            modified = TIME + i * 1000L, source = if (ext == "zip") "微信" else "下载"
        )
    }

    private fun stored(i: Int): Entry = row(i).let {
        it.copy(id = i + 1L, baseline = true, baselineTime = it.modified)
    }

    suspend fun build(index: FileIndex) {
        index.setRoots(setOf(PLAN_ROOT))
        val batch = index.begin(PLAN_ROOT, true)
        for (start in 0 until n step 192) {
            index.upsert(batch, List(minOf(192, n - start)) { row(start + it) })
        }
        index.finishDirectory(batch, "$PLAN_ROOT/Download")
        index.finishDirectory(batch, PLAN_ROOT)
        index.finish(batch, true)
        check(index.stats().count == n.toLong())
        index.maintenance()
    }

    private fun expected(residue: Int, offset: Int = 0) = (n - 1 downTo 0).asSequence()
        .filter { if (residue == 4) it % 128 >= 4 else it % 128 == residue }
        .drop(offset).take(73).map(::stored).toList()

    val normal = listOf(
        SearchPlanCase("initials", "bysj", expected(0)),
        SearchPlanCase("frequent", "资料", expected(4), "head"),
        SearchPlanCase("polyphone", "cqyh", expected(2)),
        SearchPlanCase("latin", "Document", expected(3)),
        SearchPlanCase("pinyin", "biyesheji", expected(0)),
        SearchPlanCase("hanzi", "概率", expected(1)),
        SearchPlanCase("one_han", "概", expected(1)),
        SearchPlanCase("phrase", "毕业设计", expected(0)),
        SearchPlanCase("fuzzy", "~毕计", expected(0)),
        SearchPlanCase("absent", "NoSuchName941", emptyList(), "full"),
        SearchPlanCase("next", "bysj", expected(0, 72), "other", offset = 72),
        SearchPlanCase("deep", "资料", expected(4, 4037), "other", offset = 4037)
    )

    // A broad posting list with only ~55 qualifying entries per 512 rows.
    // The small fixture takes the production by_size shortcut before FTS.
    fun commonWithSize() = SearchPlanCase(
        "filtered", "资料 size:>100MB",
        (n - 1 downTo 0).asSequence().filter { it % 128 >= 4 && it % 9 == 0 }
            .take(73).map(::stored).toList(),
        if (n == 16_384) "other" else "recent"
    )

    private val order = compareByDescending<Entry> { it.eventTime }.thenByDescending { it.id }
    private val sparse by lazy { (0 until n step 128).map(::stored) }

    /** Mutate only this fixture's event column and, for variants enforcing MATCH, one posting. */
    fun timelines(db: SQLiteDatabase, variant: SearchPlanVariant): Sequence<SearchPlanCase> = sequence {
        val guarded = variant.guarded
        val ranked = variant == SearchPlanVariant.RANKED
        val random = Random(41)
        val target = expected(0).last().eventTime
        val shuffled = sparse.associate { it.id to TIME + random.nextInt(n) * 1000L }
        val reversed = sparse.associate { it.id to TIME + (n - it.id) * 1000L }
        val updates = (sparse.dropLast(100).shuffled(random).take(32)).associate {
            it.id to TIME + (n - random.nextInt(650, 8000)) * 1000L
        }
        val promoted = if (guarded) "recent" else "retry"
        val scenarios = mutableListOf(
            Triple("tie", mapOf(1L to target), "recent"),
            Triple("older_id_wins", mapOf(1L to target + 1L), promoted),
            Triple("edits", updates, promoted),
            Triple("shuffled", shuffled, null),
            Triple("reverse", reversed, "full")
        )
        if (guarded) {
            // Thirty-three nonmatching old IDs tie the 73rd item, then outrank it.
            // These rows must not consume the page limit before exact filtering.
            scenarios.add(Triple("crowd_tie", (2L..34L).associateWith { target }, "recent"))
            scenarios.add(Triple("crowd_wins", (2L..34L).associateWith { target + 1L },
                if (ranked) "recent" else "retry"))
        }
        if (ranked) {
            val crowd = (2L..2065L).filter { it % 128L != 1L }
            check(crowd.size == 2048)
            scenarios.add(Triple("crowd_wide", crowd.associateWith { target + 1L }, "recent"))
            // Demote 24 of the 96 newest matches, then all but the first four.
            // The first 512 positions still look promising in both cases.
            scenarios.add(Triple("late_tail", sparse.takeLast(96).take(24).associate { it.id to TIME - 1 }, "retry"))
            scenarios.add(Triple("only_head", sparse.dropLast(4).associate { it.id to TIME - 1 }, "retry"))
        }
        scenarios.add(Triple("reset", emptyMap(), "recent"))
        var previousNonMatches = emptySet<Long>()
        for ((label, changes, route) in scenarios) {
            val rows = sparse.map { it.copy(baselineTime = changes[it.id] ?: it.modified) }
            val nonMatches = changes.keys.filterTo(mutableSetOf()) { it % 128L != 1L }
            db.beginTransactionNonExclusive()
            try {
                db.compileStatement("UPDATE files SET event_time=? WHERE id=?").use { statement ->
                    for (row in rows) {
                        statement.bindLong(1, row.eventTime)
                        statement.bindLong(2, row.id)
                        check(statement.executeUpdateDelete() == 1)
                    }
                    // Restore every displaced row before the next independent scenario.
                    for (id in previousNonMatches + nonMatches) {
                        statement.bindLong(1, changes[id] ?: (TIME + (id - 1L) * 1000L))
                        statement.bindLong(2, id)
                        check(statement.executeUpdateDelete() == 1)
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            previousNonMatches = nonMatches
            val page = rows.sortedWith(order).take(73)
            yield(SearchPlanCase(label, "bysj", page, route))
            if (variant.checksPostings && label == "older_id_wins") {
                // Repeated search arguments shift the MATCH parameter number.
                val repeated = "bysj bysj 毕业 毕业"
                check(page.last().id == 1L)
                yield(SearchPlanCase("repeated_terms", repeated, page))
                val tokens = db.rawQuery("SELECT tokens FROM grams WHERE docid=1", null).use {
                    check(it.moveToFirst())
                    it.getString(0)
                }
                try {
                    db.execSQL("DELETE FROM grams WHERE docid=1")
                    yield(SearchPlanCase("missing_posting", "bysj", expected(0)))
                    db.execSQL("INSERT INTO grams(docid,tokens) VALUES(1,?)", arrayOf(Grams.index("bysj")))
                    yield(SearchPlanCase("stale_posting", repeated, expected(0)))
                } finally {
                    db.execSQL("DELETE FROM grams WHERE docid=1")
                    db.execSQL("INSERT INTO grams(docid,tokens) VALUES(1,?)", arrayOf(tokens))
                }
            }
        }
    }

    suspend fun grants(index: FileIndex): List<SearchPlanCase> {
        val both = setOf(PLAN_ROOT, CARD)
        index.setRoots(both)
        val scan = index.begin(CARD, true)
        val card = List(96) { k ->
            val name = "毕业设计-$k.pdf"
            Entry(
                "$CARD/Download/$name", name, root = CARD, kind = "文档", ext = "pdf",
                source = if (k % 3 == 0) "微信" else "浏览器",
                hidden = k % 5 == 0, pending = k % 7 == 0, modified = TIME + n * 1000L,
                seen = SEEN, confirmed = SEEN
            )
        }
        index.upsert(scan, card)
        check(!index.isReady(CARD))
        val newRows = card.mapIndexed { k, row ->
            row.copy(id = n + k + 1L, baseline = true, baselineTime = row.modified)
        }
        val all = (newRows + sparse).sortedWith(order)
        fun rows(roots: Set<String>, hidden: Boolean = false, pending: Boolean = false, source: String = "") =
            all.filter { it.root in roots && it.pending == pending && (hidden || !it.hidden) &&
                (source.isEmpty() || it.source == source) }.take(73)
        val cardOnly = setOf(CARD)
        return listOf(
            SearchPlanCase("older_root", "bysj", expected(0), null),
            SearchPlanCase("new_root", "bysj", rows(cardOnly), null, roots = cardOnly),
            SearchPlanCase("both", "bysj", rows(both), null, roots = both),
            SearchPlanCase("hidden", "bysj", rows(both, hidden = true), "head", roots = both, hidden = true),
            SearchPlanCase("source", "bysj", rows(both, source = "微信"), null, roots = both, source = "微信"),
            SearchPlanCase("pending", "bysj is:pending", rows(both, pending = true), "other", roots = both),
            SearchPlanCase("revoked", "bysj", emptyList(), "other", roots = emptySet()),
            SearchPlanCase("regranted", "bysj", rows(both), null, roots = both)
        )
    }
}
