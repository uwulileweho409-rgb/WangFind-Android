package com.wangfind.android.storage

import android.os.FileObserver
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchLifecycleTest {
    private val root = File("/virtual")
    private val downloads = File(root, "Download")
    private val desired = setOf(root.path, downloads.path, "$downloads/微信")
    private fun event(dir: File, kind: Int, name: String?): Request =
        checkNotNull(watchEvent(dir, kind, name, desired))

    @Test fun aCloseForAnOldOccupantCannotPublishAnotherDownloadAtTheSamePath() {
        val batch = EventBatch()
        for (kind in listOf(FileObserver.DELETE, FileObserver.MOVED_FROM, FileObserver.CREATE,
            FileObserver.MOVED_TO, FileObserver.ATTRIB)
        ) {
            batch.add(event(downloads, FileObserver.CLOSE_WRITE, "x.pdf"))
            batch.add(event(downloads, kind, "x.pdf"))
            assertTrue(checkNotNull(batch.drain()).closed.isEmpty())
        }
        batch.add(event(downloads, FileObserver.MOVED_TO, "x.pdf"))
        batch.add(event(downloads, FileObserver.CLOSE_WRITE, "x.pdf"))
        assertEquals(setOf("$downloads/x.pdf"), checkNotNull(batch.drain()).closed)
    }

    @Test fun watcherInvalidationRetiresDescendantClosuresAndSurvivesBatching() {
        val batch = EventBatch()
        batch.add(event(downloads, FileObserver.CLOSE_WRITE, "a.pdf"))
        batch.add(event(File(downloads, "微信"), FileObserver.CLOSE_WRITE, "b.pdf"))
        batch.add(event(root, FileObserver.CLOSE_WRITE, "Download-old.pdf"))
        batch.add(event(downloads, FileObserver.MOVE_SELF, null))
        batch.add(event(root, FileObserver.CREATE, "Download"))
        val observed = checkNotNull(batch.drain())
        assertTrue(observed.refreshWatches)
        assertTrue(root in observed.directories)
        assertEquals(setOf("$root/Download-old.pdf"), observed.closed)
        batch.add(event(root, FileObserver.CLOSE_WRITE, "ordinary.pdf"))
        assertFalse(checkNotNull(batch.drain()).refreshWatches)
    }

    @Test fun replacementTransitionsRequestFreshDescriptorsButNotPrematureCompletion() {
        for (kind in listOf(FileObserver.CREATE, FileObserver.DELETE,
            FileObserver.MOVED_FROM, FileObserver.MOVED_TO)
        ) {
            val request = event(root, kind, "Download")
            assertTrue(request.refreshWatches)
            assertTrue(request.closed.isEmpty())
        }
        val self = event(downloads, FileObserver.DELETE_SELF, null)
        assertTrue(self.refreshWatches)
        assertEquals(setOf(root), self.directories)
        assertFalse(event(root, FileObserver.CREATE, "other").refreshWatches)
    }

    @Test fun internalAndUnsafeNamesNeverScheduleAnObserverScan() {
        for (name in listOf(".wangfind-trash", ".WangFind-Work-abc", ".", "..", "../x", "x\u0000y")) {
            assertNull(watchEvent(downloads, FileObserver.CREATE, name, desired))
        }
    }

    @Test fun confirmationsKeepTheShortestRetryBudgetAndEscalateBursts() {
        val batch = EventBatch()
        repeat(500) { i ->
            batch.add(Request(directories = setOf(File(root, "folder$i")), confirmations = 3))
        }
        batch.add(Request(directories = setOf(downloads), confirmations = 1))
        val next = checkNotNull(batch.drain())
        assertEquals(Scope.VERIFY, next.scope)
        assertEquals(1, next.confirmations)
        assertTrue(next.directories.size <= 160)
        batch.add(Request(confirmations = 2))
        assertEquals(2, checkNotNull(batch.drain()).confirmations)
    }
}
