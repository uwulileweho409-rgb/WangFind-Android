package com.wangfind.android.jobs

import com.wangfind.android.WangFind
import com.wangfind.android.model.Op
import com.wangfind.android.ops.FileOps
import com.wangfind.android.storage.Browser
import java.io.File
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = WangFind::class)
class Dev14PurgeProgressTest : QueueGrantFixture() {
    @Test fun aSinglePurgeNeverReportsTwoOfOne() = checkCounts(1)

    @Test fun eachPurgeReportsItsOwnPositionAfterCommitting() = checkCounts(2)

    private fun checkCounts(total: Int) = runBlocking {
        val ops = FileOps(listOf(primary, card), File(app.filesDir, "recovery"))
        val selection = (1..total).map { Browser.trash(ops.trash(original("item-$it"))) }
        val committed = CopyOnWriteArrayList<String>()
        val counts = CopyOnWriteArrayList<String>()
        // Each root unlink publishes its commit just before reporting the file.
        // Advance the virtual clock inline to sample even two adjacent tiny files.
        val commits = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            queue.commits.collect {
                if (it.op == Op.PURGE) {
                    committed.add(requireNotNull(it.removed).path)
                    ShadowSystemClock.advanceBy(Duration.ofMillis(150))
                }
            }
        }
        val progress = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            queue.progress.filterNotNull().collect {
                if (it.title == "永久删除" && " / " in it.detail) counts.add(it.detail.substringBefore(" ·"))
            }
        }
        try {
            val result = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(15_000) { queue.results.first() }
            }
            assertTrue(queue.submit(Command.Files(Op.PURGE, selection)))
            val done = result.await()
            assertFalse(done.message, done.failed)
        } finally {
            progress.cancelAndJoin()
            commits.cancelAndJoin()
        }
        assertEquals(selection.map { it.path }, committed)
        assertTrue(ops.listTrash().isEmpty())
        assertEquals((1..total).map { "$it / $total" }, counts)
    }
}
