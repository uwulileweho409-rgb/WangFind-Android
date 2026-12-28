package com.wangfind.android.index

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.model.Entry
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** An old ID can move between volumes. Only the live row and current access grant own the result. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class, shadows = [SearchPlanDatabase::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class SearchPlanOwnershipTest {
    @Test fun promotedIdsRespectTheCurrentOwnerAndCannotSurviveRegrant() = runBlocking<Unit> {
        val context: Context = ApplicationProvider.getApplicationContext()
        val name = "ownership-${UUID.randomUUID()}.db"
        check(!context.getDatabasePath(name).exists())
        try {
            pairedSearchIndex(context, name).use { index ->
                val corpus = SearchPlanCorpus(16_384)
                corpus.build(index)
                val page = corpus.normal.first().expected
                val time = page[66].eventTime + 1L
                suspend fun original(i: Int): Entry = checkNotNull(
                    index.get("$PLAN_ROOT/Download/毕业设计_${i.toString().padStart(6, '0')}.pdf")
                )
                val first = original(0)
                val second = original(128)
                val third = original(256)
                val card = "${PLAN_ROOT}2"
                val both = setOf(PLAN_ROOT, card)
                index.setRoots(both)
                val target = "$card/Download/${first.name}"
                val cardScan = index.begin(card, true)
                index.relocate(first.path, target, card)
                val moved = checkNotNull(index.get(target))
                check(moved.id == first.id && moved.root == card && index.get(first.path) == null)
                index.upsert(cardScan, listOf(moved.copy(added = time)))
                index.finish(cardScan, true)
                val scan = index.begin(PLAN_ROOT, false)
                index.upsert(scan, listOf(
                    second.copy(added = time + 1L, pending = true),
                    third.copy(added = time + 2L, hidden = true)
                ))
                index.finish(scan, true)
                val promoted = checkNotNull(index.get(target))
                val waiting = original(128)
                val hidden = original(256)
                check(promoted.id == 1L && promoted.eventTime == time && promoted.root == card)
                check(waiting.id == 129L && waiting.pending && waiting.eventTime == time + 1L)
                check(hidden.id == 257L && hidden.hidden && hidden.eventTime == time + 2L)
                val order = compareByDescending<Entry> { it.eventTime }.thenByDescending { it.id }
                val mixed = (page + promoted).sortedWith(order).take(73)
                val visible = (page + hidden).sortedWith(order).take(73)
                val all = SearchPlanCase("both", "bysj", mixed, roots = both)
                val primary = SearchPlanCase("primary", "bysj", page)
                val cases = listOf(
                    all, primary,
                    SearchPlanCase("hidden", "bysj", visible, hidden = true),
                    SearchPlanCase("card", "bysj", listOf(promoted), "full", roots = setOf(card)),
                    SearchPlanCase("waiting", "bysj is:pending", listOf(waiting), "other", roots = both)
                )
                for (variant in SearchPlanVariant.entries.filter { it.checksPostings }) {
                    for (case in cases) {
                        index.setRoots(case.roots)
                        for (enabled in listOf(false, true)) {
                            val trace = SearchPlanAttempt(enabled, variant)
                            val rows = withContext(searchAttempt.asContextElement(trace)) { case.read(index) }
                            check(rows == case.expected) { "Incorrect permissions for ${case.name}" }
                            if (enabled) check(trace.route == case.route)
                        }
                    }
                    index.setRoots(both)
                    revokeAndRegrant(index, all, primary, variant)
                }
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    private suspend fun revokeAndRegrant(
        index: FileIndex, both: SearchPlanCase, primary: SearchPlanCase, variant: SearchPlanVariant
    ) =
        supervisorScope {
            val gate = SearchPlanGate()
            val probe = SearchPlanAttempt(true, variant, gate = gate)
            val stale = async(Dispatchers.IO + searchAttempt.asContextElement(probe)) { both.read(index) }
            try {
                check(gate.started.await(10, TimeUnit.SECONDS))
                index.setRoots(primary.roots)
                check(gate.signal?.isCanceled == true)
                check(primary.read(index) == primary.expected)
                index.setRoots(both.roots)
            } finally {
                gate.release.countDown()
            }
            check(runCatching { stale.await() }.exceptionOrNull() is CancellationException)
            check(both.read(index) == both.expected)
        }
}
