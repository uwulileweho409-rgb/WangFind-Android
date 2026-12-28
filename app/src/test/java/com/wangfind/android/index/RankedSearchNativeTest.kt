package com.wangfind.android.index

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Sort
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** No SQLite shadow. Exercise the default FileIndex path and independent oracles. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class RankedSearchNativeTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val roots = setOf(PLAN_ROOT)

    @Test fun defaultPathMatchesAnUnrestrictedSearchAndKeepsPagingAndProjection() = fixture { name, corpus ->
        FileIndex(context, name).use { index ->
            FileIndex(context, name) { false }.use { baseline ->
                FileIndex(context, name) { true }.use { forced ->
                    suspend fun verify(case: SearchPlanCase) {
                        index.setRoots(case.roots)
                        baseline.setRoots(case.roots)
                        forced.setRoots(case.roots)
                        val actual = case.read(index)
                        check(actual == case.expected && actual == case.read(baseline) && actual == case.read(forced)) {
                            case.name
                        }
                        check(actual.map(Entry::id).distinct().size == actual.size)
                    }
                    for (case in corpus.normal) verify(case)
                    verify(corpus.commonWithSize())
                    IndexDatabase(context, name).use { db ->
                        for (case in corpus.timelines(db.writableDatabase, SearchPlanVariant.RANKED)) verify(case)
                    }
                    val repeated = "bysj bysj 毕业 毕业"
                    val page = index.search(repeated, Sort.NEWEST, 73)
                    check(page == corpus.normal.first().expected)
                    val hints = index.matchHints(repeated, page)
                    check(hints.size == 73 && hints == baseline.matchHints("bysj 毕业", page))
                    val next = index.search(repeated, Sort.NEWEST, 73, offset = 72)
                    check(page.last() == next.first())
                    check((page.take(72) + next) == baseline.search(repeated, Sort.NEWEST, 145))
                    for (case in corpus.grants(index)) verify(case)
                }
            }
        }
    }

    @Test fun ineligibleRequestsAndMissingFtsNeverEnterTheRankedBranch() = fixture { name, corpus ->
        fun onlyOriginalPath() = FileIndex(context, name) { error("unexpected ranked attempt") }
        onlyOriginalPath().use { index ->
            index.setRoots(roots)
            val first = corpus.normal.first().expected
            for (order in Sort.entries.filterNot { it == Sort.NEWEST }) {
                check(index.search("bysj", order, 73).size == 73)
            }
            check(index.search("bysj", Sort.NEWEST, 72) == first.take(72))
            check(index.search("bysj", Sort.NEWEST, 73, offset = 72).first() == first.last())
            check(index.search("bysj", Sort.NEWEST, 73, inbox = true) == first)
            check(index.search("bysj is:pending", Sort.NEWEST, 73).isEmpty())
            check(index.search("bysj is:pending", Sort.NEWEST, 73, allowPending = false).isEmpty())
            check(index.search("path:Download", Sort.NEWEST, 73).size == 73)
            check(corpus.commonWithSize().read(index) == corpus.commonWithSize().expected)
        }
        // Simulate an OEM without FTS4 in this disposable derived database only.
        IndexDatabase(context, name).use { db ->
            db.writableDatabase.execSQL("DROP TRIGGER remove_grams")
            db.writableDatabase.execSQL("DROP TABLE grams")
        }
        onlyOriginalPath().use { index ->
            index.setRoots(roots)
            for (case in corpus.normal.take(9)) check(case.read(index) == case.expected)
        }
    }

    @Test fun aWriteBetweenPrefixAndCandidateCannotLeaveAStaleTopRow() = fixture { name, corpus ->
        val prefix = CountDownLatch(1)
        val release = CountDownLatch(1)
        FileIndex(context, name) {
            prefix.countDown()
            check(release.await(15, TimeUnit.SECONDS))
            true
        }.use { index ->
            index.setRoots(roots)
            val old = corpus.normal.first().expected
            val query = async(Dispatchers.IO) { index.search("bysj", Sort.NEWEST, 73) }
            try {
                check(prefix.await(10, TimeUnit.SECONDS))
                IndexDatabase(context, name).use { helper ->
                    val db = helper.writableDatabase
                    db.beginTransactionNonExclusive()
                    try {
                        db.execSQL("UPDATE files SET hidden=1 WHERE id=?", arrayOf(old.first().id))
                        db.execSQL("UPDATE files SET event_time=? WHERE id=1", arrayOf(old.first().eventTime + 1L))
                        db.setTransactionSuccessful()
                    } finally {
                        db.endTransaction()
                    }
                }
            } finally {
                release.countDown()
            }
            val page = query.await()
            check(page.first().id == 1L && page.drop(1) == old.drop(1))
            check(page.none { it.id == old.first().id })
        }
    }

    @Test fun countTracksCommittedRowsEvenAfterHighWaterChurnAndFailedTransactions() =
        fixture(sequence = 900_000L) { name, corpus ->
            val card = "${PLAN_ROOT}2"
            val seen = mutableListOf<Long>()
            FileIndex(context, name) { rows ->
                seen.add(rows)
                RankedSearch.largeEnough(rows)
            }.use { index ->
                index.setRoots(roots + card)
                IndexDatabase(context, name).use { helper ->
                    val db = helper.writableDatabase
                    suspend fun verify(extra: Int) {
                        val expected = corpus.n + extra.toLong()
                        val actual = db.compileStatement("SELECT count(*) FROM files").use { it.simpleQueryForLong() }
                        check(actual == expected)
                        seen.clear()
                        val page = index.search("bysj", Sort.NEWEST, 73)
                        check(page.size == 73 && page.all { it.id > 900_000L })
                        check(seen == listOf(actual) && !RankedSearch.largeEnough(actual))
                    }
                    fun row(path: String, dir: Boolean = false) = Entry(
                        "$card/$path", path.substringAfterLast('/'), dir, root = card, modified = 1, seen = 1
                    )
                    verify(0)
                    repeat(2) {
                        val scan = index.begin(card, true)
                        val rows = listOf(row("a", true), row("a/x"), row("b", true), row("b/y"), row("z"))
                        index.upsert(scan, rows + rows)
                        index.upsert(scan, rows)
                        verify(5)
                        db.execSQL(
                            """CREATE TRIGGER reject_rank BEFORE INSERT ON files WHEN NEW.name='stop'
                                BEGIN SELECT RAISE(ABORT,'rank rollback'); END"""
                        )
                        try {
                            val failure = runCatching { index.upsert(scan, listOf(row("tmp"), row("stop"))) }
                            check("rank rollback" in failure.exceptionOrNull()?.message.orEmpty())
                        } finally {
                            db.execSQL("DROP TRIGGER reject_rank")
                        }
                        verify(5)
                        index.relocate("$card/a", "$card/b", card)
                        verify(3)
                        index.forget("$card/b")
                        verify(1)
                        index.finish(scan, true)
                        val next = index.begin(card, true)
                        index.finishDirectory(next, card)
                        index.finish(next, true)
                        verify(0)
                        val reset = index.begin(card, true)
                        index.upsert(reset, rows)
                        verify(5)
                        index.reset(card)
                        verify(0)
                    }
                }
            }
        }

    private fun fixture(
        sequence: Long = 0L, block: suspend CoroutineScope.(String, SearchPlanCorpus) -> Unit
    ) =
        runBlocking<Unit> {
            val name = "ranked-${UUID.randomUUID()}.db"
            check(!context.getDatabasePath(name).exists())
            val corpus = SearchPlanCorpus(16_384)
            try {
                if (sequence > 0L) IndexDatabase(context, name).use { helper ->
                    helper.writableDatabase.execSQL(
                        "INSERT INTO sqlite_sequence(name,seq) VALUES('files',?)", arrayOf(sequence)
                    )
                }
                FileIndex(context, name).use { corpus.build(it) }
                block(name, corpus)
            } finally {
                context.deleteDatabase(name)
            }
        }
}
