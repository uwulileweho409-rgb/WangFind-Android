package com.wangfind.android.storage

import java.io.File
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class EventBatchTest {
    @Test fun localRefreshNeverMergesWithBootstrapMediaOrRecursiveEvents() {
        val queue = ReconcileQueue()
        val here = File("/vol/QuarkArchive")
        val there = File("/vol/other")
        queue.add(Request(Scope.FOREGROUND, media = true, auditCheckpoints = true))
        queue.add(Request(directories = setOf(here), shallow = true))
        queue.add(Request(directories = setOf(there)))
        assertEquals(Request(directories = setOf(here), shallow = true), queue.drain())
        val independent = checkNotNull(queue.drain())
        assertEquals(Scope.FOREGROUND, independent.scope)
        assertTrue(independent.media && independent.auditCheckpoints)
        assertEquals(setOf(there), independent.directories)
        assertFalse(independent.shallow)
        assertFalse(queue.hasPending())
    }

    @Test fun localFolderQueueCannotEscalateOrSilentlyDropDistinctDirectories() {
        val queue = ReconcileQueue()
        val dirs = List(181) { File("/vol/folder$it") }.toSet()
        dirs.forEach { queue.add(Request(directories = setOf(it), shallow = true)) }
        val local = checkNotNull(queue.drain())
        assertTrue(local.isLocal)
        assertEquals(Scope.EVENTS, local.scope)
        assertEquals(dirs, local.directories)
        assertFalse(queue.hasPending())
    }
    @Test fun largeTreeEditsKeepEveryExplicitRootLocalAndSeparateFromObservers() {
        val queue = ReconcileQueue()
        val parent = File("/vol/folder")
        val trees = List(202) { File(parent, "moved-$it") }.toSet()
        queue.add(Request(media = true))
        trees.forEach { tree ->
            queue.add(Request(directories = setOf(parent, tree), shallow = true, publishedTrees = setOf(tree)))
        }
        val repair = checkNotNull(queue.drain())
        assertTrue(repair.isLocal)
        assertEquals(Scope.EVENTS, repair.scope)
        assertEquals(trees + parent, repair.directories)
        assertEquals(trees, repair.publishedTrees)
        assertEquals(Request(media = true), queue.drain())
        assertFalse(queue.hasPending())
    }

    @Test fun aDueConfirmationSkipsTheOrdinaryBurstWindowWithoutRenewingItsCloseHint() {
        val batch = EventBatch()
        val dir = File("/storage/test/Download")
        assertNull(batch.batchDelay())
        batch.add(Request(directories = setOf(dir), confirmations = 1))
        assertTrue(batch.urgent())
        assertEquals(15L, batch.batchDelay())
        // The new notification still receives its full retry budget.
        batch.add(Request(media = true))
        assertTrue(batch.urgent())
        val event = checkNotNull(batch.drain())
        assertEquals(0, event.confirmations)
        assertTrue(event.closed.isEmpty())
        assertEquals(Scope.EVENTS, event.scope)
        assertEquals(setOf(dir), event.directories)
        assertTrue(event.media)
        assertFalse(batch.urgent())
        assertNull(batch.batchDelay())
        batch.add(Request(directories = setOf(dir)))
        assertFalse(batch.urgent())
        assertEquals(250L, batch.batchDelay())
        batch.add(Request(confirmations = 2))
        batch.clear()
        assertFalse(batch.urgent())
    }

    @Test fun coalescesStormAndPreservesExplicitCloseAndScope() {
        val batch = EventBatch()
        val dir = File("/storage/test/Download")
        repeat(5000) { batch.add(Request(directories = setOf(dir), closed = setOf("$dir/now.pdf"))) }
        batch.add(Request(Scope.FOREGROUND, media = true))
        assertTrue(batch.urgent())
        val event = checkNotNull(batch.drain())
        assertEquals(setOf(dir), event.directories)
        assertEquals(setOf("$dir/now.pdf"), event.closed)
        assertTrue(event.media)
        assertEquals(Scope.FOREGROUND, event.scope)
        assertNull(batch.drain())
    }

    @Test fun largeBurstsAreBoundedAndEscalateToReconciliation() {
        val batch = EventBatch()
        repeat(4000) { i ->
            batch.add(Request(directories = setOf(File("/storage/test/f$i")), closed = setOf("p$i")))
        }
        val event = checkNotNull(batch.drain())
        assertEquals(Scope.VERIFY, event.scope)
        assertTrue(event.directories.size <= 160)
        assertTrue(event.closed.size <= 2048)
        batch.add(Request(Scope.REBUILD))
        batch.add(Request())
        assertEquals(Scope.REBUILD, batch.drain()?.scope)
    }

    @Test fun nestedBoundariesNeverMatchSiblingOrOtherUser() {
        val root = "/storage/emulated/0"
        assertTrue(Boundaries.within("$root/Download/a%_.pdf", root))
        assertFalse(Boundaries.within("/storage/emulated/01/file", root))
        assertTrue(Boundaries.skipChild(Volume(File(root), "测试", "test"), File("$root/Android/DATA")))
        assertFalse(Boundaries.skipChild(Volume(File(root), "测试", "test"), File("$root/Android/media")))
        assertTrue(Boundaries.internal(".WangFind-Trash"))
        assertTrue(Boundaries.internal(".wangfind-work-123"))
    }

    @Test fun confirmationCanPromoteAnOrdinaryBatchAlreadyWaitingOnMedia() = runBlocking {
        // Stretch only the ordinary coalescing window. A due confirmation must
        // interrupt it without restoring a stale close or losing the media hint.
        val batch = EventBatch(burstMillis = 60_000L)
        val dir = File("/storage/test/Download")
        val path = File(dir, "文件.pdf").path
        batch.add(Request(media = true, closed = setOf(path)))
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { batch.next() }
        assertFalse(waiting.isCompleted)
        batch.add(Request(invalidated = setOf(path)))
        batch.add(Request(directories = setOf(dir), confirmations = 1))
        val event = checkNotNull(withTimeout(5_000) { waiting.await() })
        assertTrue(event.media)
        assertEquals(setOf(dir), event.directories)
        assertTrue(event.closed.isEmpty())
        assertEquals(0, event.confirmations)
        assertNull(batch.next())
    }

    @Test fun clearedWaiterCannotConsumeEventsFromTheNextBatch() = runBlocking {
        val batch = EventBatch(burstMillis = 60_000L)
        val path = "/storage/test/Download/old.pdf"
        batch.add(Request(closed = setOf(path)))
        val old = async(start = CoroutineStart.UNDISPATCHED) { batch.next() }
        batch.clear()
        batch.add(Request(media = true))
        assertNull(withTimeout(5_000) { old.await() })
        val next = checkNotNull(batch.drain())
        assertTrue(next.media)
        assertTrue(next.closed.isEmpty())
    }
}
