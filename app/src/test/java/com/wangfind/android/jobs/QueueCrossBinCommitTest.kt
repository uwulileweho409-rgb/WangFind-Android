package com.wangfind.android.jobs

import com.wangfind.android.WangFind
import com.wangfind.android.model.Op
import com.wangfind.android.ops.FileOps
import com.wangfind.android.ops.TRASH
import com.wangfind.android.storage.Browser
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = WangFind::class)
class QueueCrossBinCommitTest : QueueGrantFixture() {
    private val receipts get() = File(app.filesDir, "recovery")

    @Test fun mixedMovePublishesOnlyTheRealReceiptBeforeAThirdItemWaits() = runBlocking<Unit> {
        val remote = original("cross.txt")
        val local = File(card, "local.txt").apply { writeText("same volume") }
        val blocked = original("blocked.txt")
        val target = File(card, "target").apply { assertTrue(mkdir()) }
        val occupied = File(target, blocked.name).apply { writeText("occupied") }
        val rows = listOf(remote, local, blocked).map { entry(it) }
        val events = CopyOnWriteArrayList<CommittedMutation>()
        val watch = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            queue.commits.collect { events.add(it) }
        }
        try {
            val outcome = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(20_000) { queue.results.first() }
            }
            assertTrue(queue.submit(Command.Files(Op.CUT, rows, destination = target)))
            val conflict = prompt(blocked.name)
            assertTrue(queue.rows.value.single().running)
            val record = FileOps(listOf(primary, card), receipts).listTrash().single()
            assertEquals(remote, record.original)
            assertEquals("source-cross.txt", File(primary, "$TRASH/${record.id}/data").readText())
            assertEquals("source-cross.txt", File(target, remote.name).readText())
            assertEquals("same volume", File(target, local.name).readText())
            assertFalse(remote.exists())
            assertFalse(local.exists())
            assertEquals(rows.take(2), events.map { it.removed })
            assertTrue(events.all { it.op == Op.CUT && queue.isCurrentCommit(it) })
            assertEquals(setOf(primary, target), events[0].parents)
            assertEquals(Browser.trash(record), events[0].added)
            assertNull("A same-volume move must not reuse the previous receipt", events[1].added)
            assertTrue(queue.resolve(conflict, null))
            assertTrue("Moving must not offer a trash-only undo", outcome.await().recover.isEmpty())
            assertEquals(2, events.size)
            assertEquals("occupied", occupied.readText())
            assertEquals("source-blocked.txt", blocked.readText())
        } finally {
            queue.collision.value?.let { queue.resolve(it, null) }
            watch.cancelAndJoin()
        }
    }

    @Test fun aPublishedCopyWithoutSourceRemovalCannotProduceABinReceipt() = runBlocking<Unit> {
        val source = original("retained.txt")
        assertTrue(receipts.createNewFile())
        receipts.writeText("recovery unavailable")
        val events = CopyOnWriteArrayList<CommittedMutation>()
        val watch = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            queue.commits.collect { events.add(it) }
        }
        try {
            val outcome = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(15_000) { queue.results.first() }
            }
            assertTrue(queue.submit(Command.Files(Op.CUT, listOf(entry(source)), destination = card)))
            val done = outcome.await()
            assertTrue(done.failed)
            assertTrue(done.recover.isEmpty())
            assertNull(queue.retry.value)
            assertEquals("source-retained.txt", source.readText())
            assertEquals("source-retained.txt", File(card, source.name).readText())
            assertEquals("recovery unavailable", receipts.readText())
            assertTrue(events.none { it.added != null || it.removed != null })
        } finally {
            watch.cancelAndJoin()
        }
    }
}
