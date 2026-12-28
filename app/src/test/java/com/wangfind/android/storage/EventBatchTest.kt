package com.wangfind.android.storage

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class EventBatchTest {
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
}
