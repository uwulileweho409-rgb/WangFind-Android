package com.wangfind.android.ops

import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Local JVM only. Occupy a vacated name after the second successful rename. */
class PartialBatchRenameTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun rollbackBlockedByOldNameIsNotAnOrdinaryConflict() = interrupt(cancel = false, block = true)
    @Test fun rollbackBlockedByOldNameIsNotAnOrdinaryCancellation() = interrupt(cancel = true, block = true)
    @Test fun aCompleteRollbackStillReportsTheOriginalCollision() = interrupt(cancel = false, block = false)
    @Test fun aCompleteRollbackStillReportsTheOriginalCancellation() = interrupt(cancel = true, block = false)

    @Test fun rollbackMustNotAttemptAnUnauthorizedMove() {
        val root = temp.newFolder("root").canonicalFile
        val first = File(root, "a.txt").apply { writeText("before") }
        val second = File(root, "b.txt").apply { writeText("unchanged") }
        var granted = true
        val ops = FileOps(listOf(root), temp.newFolder("records").canonicalFile,
            progress = { if (it.files == 1L) granted = false }
        ).onCommitCheck { if (!granted) throw SecurityException() }
        val failure = runCatching {
            ops.batchRename(linkedMapOf(first to "moved.txt", second to "refused.txt"))
        }.exceptionOrNull()
        assertFalse(granted)
        assertFalse("Must not rename after grant revocation", first.exists())
        assertEquals("before", File(root, "moved.txt").readText())
        assertEquals("unchanged", second.readText())
        assertFalse(File(root, "refused.txt").exists())
        assertTrue(failure is IOException && failure.cause is SecurityException)
        assertTrue(failure?.message.orEmpty().contains("原名"))
    }

    private fun interrupt(cancel: Boolean, block: Boolean) {
        val root = temp.newFolder("volume").canonicalFile
        val old = (1..3).map { File(root, "old-$it.txt").apply { writeText("original-$it") } }
        val next = (1..3).map { File(root, "new-$it.txt") }
        val plan = linkedMapOf<File, String>()
        old.indices.forEach { plan[old[it]] = next[it].name }
        val sent = mutableListOf<File>()
        var injected = false
        var stop = false
        val ops = FileOps(listOf(root), temp.newFolder("recovery").canonicalFile,
            progress = { progress ->
                if (progress.files == 2L && !injected) {
                    assertFalse(old[0].exists())
                    assertFalse(old[1].exists())
                    assertEquals("original-2", next[1].readText())
                    // Reverse rollback should first fail for #2, then still restore #1.
                    if (block) {
                        assertTrue(old[1].createNewFile())
                        old[1].writeText("a different writer")
                    }
                    if (!cancel) {
                        assertTrue(next[2].createNewFile())
                        next[2].writeText("target was occupied")
                    }
                    injected = true
                    stop = cancel
                }
            }, cancelled = { stop }
        ).onPublished { file, _ -> sent.add(file) }
        val failure = checkNotNull(runCatching { ops.batchRename(plan) }.exceptionOrNull())
        assertTrue("Did not reach the second physical rename", injected)
        assertEquals("original-1", old[0].readText())
        assertFalse(next[0].exists())
        assertEquals("original-3", old[2].readText())
        if (cancel) assertFalse(next[2].exists()) else assertEquals("target was occupied", next[2].readText())
        assertTrue("No success announcement for a failed transaction", sent.isEmpty())
        if (!block) {
            assertEquals("original-2", old[1].readText())
            assertFalse(next[1].exists())
            if (cancel) assertTrue(failure is CancellationException)
            else assertTrue(failure is FileAlreadyExistsException)
            return
        }
        assertEquals("a different writer", old[1].readText())
        assertEquals("original-2", next[1].readText())
        assertTrue("Blocked rollback must report an explicit failure, got ${failure.javaClass.simpleName}",
            failure is IOException && failure !is FileAlreadyExistsException)
        val text = failure.message.orEmpty()
        assertTrue("Name restoration failure must be explicit", "原名" in text && "1" in text)
        assertFalse("A task message must not expose physical paths", root.path in text)
        if (cancel) assertTrue(failure.cause is CancellationException)
        else assertTrue(failure.cause is FileAlreadyExistsException)
        assertTrue("Keep the rollback error for diagnostics",
            (failure.suppressed.toList() + failure.cause?.suppressed.orEmpty().toList())
                .any { it is FileAlreadyExistsException })
    }
}
