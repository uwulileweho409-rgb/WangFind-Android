package com.wangfind.android.jobs

import com.wangfind.android.ListingFileIdentity
import com.wangfind.android.WangFind
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Op
import com.wangfind.android.ops.FileOps
import com.wangfind.android.storage.Browser
import com.wangfind.android.storage.StaleEntry
import com.wangfind.android.storage.Volumes
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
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

/** An external change does not acquire the queue's process-local monitor. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = WangFind::class, shadows = [ListingFileIdentity::class])
class QueueGroupedSourceBindingTest : QueueGrantFixture() {
    @Test fun aZipSourceWithoutAnIndexIdentityCannotChangeAfterTheReadKeyCheck() {
        val first = original("shared.txt")
        val roots = Volumes.list(app)
        val initial = entry(first).copy(identity = "")
        val selected = MutationScope.bindReadKeys(listOf(initial), roots).single()
        assertNotNull(selected.readKey)
        val guard = MutationScope.capture(Command.Files(Op.ZIP, listOf(selected), "archive.zip"), roots)
        guard.verifySource(selected, roots)
        val prior = hashMapOf<File, java.nio.file.attribute.BasicFileAttributes>()
        assertEquals(first, Browser.verified(selected, roots, snapshots = prior))
        assertEquals(selected.readKey!!.physical, prior.getValue(first).fileKey())
        val held = File(temp.root, "held.txt")
        Files.move(first.toPath(), held.toPath())
        held.copyTo(first)
        Files.setLastModifiedTime(first.toPath(), Files.getLastModifiedTime(held.toPath()))
        assertEquals(held.length(), first.length())
        assertEquals(held.lastModified(), first.lastModified())
        val after = hashMapOf<File, java.nio.file.attribute.BasicFileAttributes>()
        assertThrows(StaleEntry::class.java) { Browser.verified(selected, roots, snapshots = after) }
        assertTrue(after.isEmpty())
    }

    @Test fun batchRejectsFirstReplacementDuringFinalCheckOfLast() = checkGroup(Op.BATCH_RENAME)
    @Test fun zipRejectsFirstReplacementDuringFinalCheckOfLast() = checkGroup(Op.ZIP)

    private fun checkGroup(op: Op) = runBlocking<Unit> {
        android.database.sqlite.SQLiteDatabase.create(null).close()
        val first = File(primary, "a.txt").apply {
            writeText("original")
            assertTrue(setLastModified(1_700_000_000_000L))
        }
        val last = original("b.txt")
        val held = File(temp.root, "held.txt")
        val lock = checkNotNull(FileOps::class.java.getDeclaredField("writeLock").apply {
            isAccessible = true
        }.get(null))
        val firstChecked = AtomicBoolean()
        val replaced = AtomicReference<Entry?>(null)
        val events = CopyOnWriteArrayList<CommittedMutation>()
        val watch = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            queue.commits.collect { events.add(it) }
        }
        ListingFileIdentity.root = primary
        try {
            val before = entry(first)
            val selected = listOf(before, entry(last)).map { it.copy(ext = "txt") }
            assertTrue(selected.all { it.identity.isNotBlank() })
            ListingFileIdentity.onVisibleStat = { file ->
                // Ignore readiness queries, earlier grant checks, and unrelated index callbacks.
                if (Thread.holdsLock(lock) && Thread.currentThread().stackTrace.any {
                        it.className == OperationQueue::class.java.name && it.methodName == "verifiedSources"
                    }) {
                    if (file == first) firstChecked.set(true)
                    if (file == last && firstChecked.get()) {
                        ListingFileIdentity.onVisibleStat = null
                        Files.move(first.toPath(), held.toPath())
                        first.writeText("replaced")
                        Files.setLastModifiedTime(first.toPath(), Files.getLastModifiedTime(held.toPath()))
                        replaced.set(entry(first))
                    }
                }
            }
            val completion = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(20_000) { queue.results.first() }
            }
            val name = if (op == Op.ZIP) "group.zip" else "group"
            assertTrue(queue.submit(Command.Files(op, selected, name)))
            val result = completion.await()
            val changed = checkNotNull(replaced.get()) { "The last source never triggered the controlled replacement" }
            assertEquals(before.path, changed.path)
            assertEquals(before.size, changed.size)
            assertEquals(before.modified, changed.modified)
            assertTrue(changed.identity.isNotBlank())
            assertNotEquals(before.identity, changed.identity)
            assertEquals("original", held.readText())
            val unchanged = first.isFile && first.readText() == "replaced" && entry(first).identity == changed.identity &&
                last.isFile && last.readText() == "source-b.txt" && entry(last).identity == selected.last().identity
            val published = listOf("group01.txt", "group02.txt", "group.zip").any { File(primary, it).exists() }
            assertTrue("$op failed=${result.failed} unchanged=$unchanged published=$published events=${events.size}",
                result.failed && unchanged && !published && events.isEmpty())
            assertEquals(setOf(first, last), primary.listFiles()!!.toSet())
            assertTrue(result.recover.isEmpty())
            assertNull(result.location)
            assertNull(queue.collision.value)
            assertNull(queue.retry.value)
        } finally {
            ListingFileIdentity.onVisibleStat = null
            ListingFileIdentity.root = null
            watch.cancelAndJoin()
        }
    }
}
