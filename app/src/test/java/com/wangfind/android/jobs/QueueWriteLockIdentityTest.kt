package com.wangfind.android.jobs

import com.wangfind.android.ListingFileIdentity
import com.wangfind.android.WangFind
import com.wangfind.android.model.Op
import com.wangfind.android.ops.FileOps
import com.wangfind.android.ops.TRASH
import com.wangfind.android.storage.Browser
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The queue handed FileOps a verified File, but FileOps may wait for a different writer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = WangFind::class, shadows = [ListingFileIdentity::class])
class QueueWriteLockIdentityTest : QueueGrantFixture() {
    @Before fun loadNativeRuntimeBeforeContending() {
        // Opening Robolectric SQLite unpacks the native runtime (including fonts). That
        // setup must finish before, not during, the bounded wait on the writer monitor.
        runBlocking { app.index.history() }
    }

    private fun awaitWriter(lock: Any) {
        // The Android compile bootclasspath does not include java.management. This JVM-only
        // test still requires a real, owned monitor and a matching worker stack (JDK 17).
        val bean = Class.forName("java.lang.management.ManagementFactory")
            .getMethod("getThreadMXBean").invoke(null)
        val api = Class.forName("java.lang.management.ThreadMXBean")
        val ids = api.getMethod("getAllThreadIds")
        val infos = api.getMethod("getThreadInfo", LongArray::class.java, Integer.TYPE)
        val info = Class.forName("java.lang.management.ThreadInfo")
        val state = info.getMethod("getThreadState")
        val lockOwner = info.getMethod("getLockOwnerId")
        val heldLock = info.getMethod("getLockInfo")
        val lockHash = Class.forName("java.lang.management.LockInfo").getMethod("getIdentityHashCode")
        val stack = info.getMethod("getStackTrace")
        val owner = Thread.currentThread().id
        val monitor = System.identityHashCode(lock)
        repeat(600) {
            val workers = infos.invoke(bean, ids.invoke(bean), 32) as Array<*>
            val blocked = workers.filterNotNull().any { worker ->
                state.invoke(worker) == Thread.State.BLOCKED && lockOwner.invoke(worker) == owner &&
                    heldLock.invoke(worker)?.let { lockHash.invoke(it) } == monitor &&
                    (stack.invoke(worker) as Array<*>).any {
                        it is StackTraceElement && it.className == FileOps::class.java.name && it.methodName == "write"
                    }
            }
            if (blocked) return
            Thread.sleep(10)
        }
        val workers = Thread.getAllStackTraces().values.filter { frames ->
            frames.any { it.className.startsWith("com.wangfind.android.jobs.OperationQueue") }
        }.map { frames -> frames.take(18).map { it.className + "." + it.methodName } }
        fail("No worker on the FileOps writer monitor, queue=" +
            queue.rows.value.map { it.running to it.status } + ", workers=" + workers)
    }

    private fun checkWaitingSource(op: Op, replace: Boolean = true) = runBlocking<Unit> {
        ListingFileIdentity.root = primary
        try {
            val source = File(primary, "single.txt").apply {
                writeText("original")
                assertTrue(setLastModified(1_700_000_000_000L))
            }
            val captured = entry(source)
            assertTrue(captured.identity.isNotBlank())
            val held = File(temp.root, "held.txt")
            val dest = File(primary, "target").apply { assertTrue(mkdir()) }
            val command = Command.Files(
                op, listOf(captured), name = when (op) {
                    Op.RENAME -> "renamed.txt"
                    Op.BATCH_RENAME -> "group"
                    Op.ZIP -> "archive.zip"
                    else -> ""
                },
                destination = dest.takeIf { op == Op.CUT || op == Op.COPY },
            )
            val lock = checkNotNull(FileOps::class.java.getDeclaredField("writeLock").apply {
                isAccessible = true
            }.get(null))
            val completion = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(20_000) { queue.results.first() }
            }
            synchronized(lock) {
                assertTrue(queue.submit(command))
                awaitWriter(lock)
                assertEquals(captured.identity, entry(source).identity)
                if (replace) {
                    Files.move(source.toPath(), held.toPath())
                    source.writeText("replaced")
                    assertTrue(source.setLastModified(captured.modified))
                    val changed = entry(source)
                    assertEquals(captured.path, changed.path)
                    assertEquals(captured.size, changed.size)
                    assertEquals(captured.modified, changed.modified)
                    assertTrue(changed.identity.isNotBlank())
                    assertNotEquals(captured.identity, changed.identity)
                }
            }
            val result = completion.await()
            println("WF_WRITE_LOCK op=$op blocked=true replaced=$replace failed=${result.failed} " +
                "sourcePresent=${source.exists()} recoveryCount=${result.recover.size}")
            if (replace) {
                assertEquals("original", held.readText())
                assertTrue("$op mutated the same-path replacement while waiting for the lock", source.isFile)
                assertEquals("replaced", source.readText())
                assertFalse(File(primary, "renamed.txt").exists())
                assertFalse(File(primary, "group01.txt").exists())
                assertFalse(File(primary, "archive.zip").exists())
                assertFalse(File(dest, source.name).exists())
                assertTrue(File(primary, TRASH).listFiles().orEmpty().none { File(it, "data").exists() })
                assertTrue("$op must reject a changed source", result.failed)
                assertTrue(result.recover.isEmpty())
            } else {
                assertFalse(result.message, result.failed)
                assertFalse(source.exists())
                val receipt = result.recover.single()
                assertEquals(source.path, receipt.evidence)
                assertEquals("original", File(primary, "$TRASH/${receipt.path}/data").readText())
            }
        } finally {
            ListingFileIdentity.root = null
        }
    }

    @Test fun trashDoesNotAdoptAnEqualSizeAndTimeReplacementAfterWaiting() = checkWaitingSource(Op.TRASH)
    @Test fun renameDoesNotAdoptAnEqualSizeAndTimeReplacementAfterWaiting() = checkWaitingSource(Op.RENAME)
    @Test fun moveDoesNotAdoptAnEqualSizeAndTimeReplacementAfterWaiting() = checkWaitingSource(Op.CUT)
    @Test fun copyDoesNotAdoptAnEqualSizeAndTimeReplacementAfterWaiting() = checkWaitingSource(Op.COPY)
    @Test fun zipDoesNotAdoptAnEqualSizeAndTimeReplacementAfterWaiting() = checkWaitingSource(Op.ZIP)
    @Test fun batchDoesNotAdoptAnEqualSizeAndTimeReplacementAfterWaiting() = checkWaitingSource(Op.BATCH_RENAME)
    @Test fun unchangedFileCanStillBeTrashedAfterWaiting() = checkWaitingSource(Op.TRASH, replace = false)

    @Test fun createCannotPublishUnderAReplacementDirectoryAfterWaiting() = runBlocking<Unit> {
        val folder = File(primary, "chosen").apply { assertTrue(mkdir()) }
        val held = File(primary, "held")
        val lock = checkNotNull(FileOps::class.java.getDeclaredField("writeLock").apply {
            isAccessible = true
        }.get(null))
        val completion = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(20_000) { queue.results.first() }
        }
        synchronized(lock) {
            assertTrue(queue.submit(Command.Create(folder, "new.txt", false)))
            awaitWriter(lock)
            Files.move(folder.toPath(), held.toPath())
            assertTrue(folder.mkdir())
        }
        val result = completion.await()
        assertFalse("creation redirected to another folder", File(folder, "new.txt").exists())
        assertFalse(File(held, "new.txt").exists())
        assertTrue(result.failed)
    }

    private fun whileWaiting(command: Command, change: () -> Unit) {
        val writer = queue
        val lock = checkNotNull(FileOps::class.java.getDeclaredField("writeLock").apply {
            isAccessible = true
        }.get(null))
        synchronized(lock) {
            assertTrue(writer.submit(command))
            awaitWriter(lock)
            change()
        }
    }

    private suspend fun rejectAfterWaiting(command: Command, change: () -> Unit) = coroutineScope {
        val completion = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(20_000) { queue.results.first() }
        }
        whileWaiting(command, change)
        val result = completion.await()
        assertTrue(result.message, result.failed)
        assertNull(result.location)
        assertNull(queue.collision.value)
        assertNull(queue.retry.value)
    }

    @Test fun unzipCannotAdoptAValidReplacementWhileWaiting() = runBlocking<Unit> {
        ListingFileIdentity.root = primary
        try {
            val source = File(primary, "selected.zip")
            ZipOutputStream(source.outputStream()).use {
                it.putNextEntry(ZipEntry("report.txt"))
                it.write("original".toByteArray())
                it.closeEntry()
            }
            val held = File(temp.root, "held.zip")
            val captured = entry(source)
            assertTrue(captured.identity.isNotBlank())
            rejectAfterWaiting(Command.Files(Op.UNZIP, listOf(captured))) {
                Files.move(source.toPath(), held.toPath())
                held.copyTo(source)
                assertTrue(source.setLastModified(captured.modified))
                val changed = entry(source)
                assertEquals(captured.size, changed.size)
                assertEquals(captured.modified, changed.modified)
                assertTrue(changed.identity.isNotBlank())
                assertNotEquals(captured.identity, changed.identity)
            }
            assertFalse(File(primary, "selected").exists())
            assertArrayEquals(held.readBytes(), source.readBytes())
            // Ensure an invalid input could not have produced a false positive.
            val ops = FileOps(listOf(primary, card), File(app.filesDir, "recovery"))
            val control = ops.unzip(source, primary, "control")
            assertEquals("original", File(control, "report.txt").readText())
        } finally {
            ListingFileIdentity.root = null
        }
    }

    @Test fun restoreCannotFollowAReplacementFolderWhileWaiting() = runBlocking<Unit> {
        val folder = File(primary, "chosen").apply { assertTrue(mkdir()) }
        val held = File(primary, "held")
        val ops = FileOps(listOf(primary, card), File(app.filesDir, "recovery"))
        val saved = ops.trash(original("report"))
        rejectAfterWaiting(Command.Files(Op.RESTORE, listOf(Browser.trash(saved)), destination = folder)) {
            Files.move(folder.toPath(), held.toPath())
            assertTrue(folder.mkdir())
        }
        assertTrue(folder.listFiles()!!.isEmpty())
        assertTrue(held.listFiles()!!.isEmpty())
        assertFalse(File(primary, "report").exists())
        assertEquals(saved, ops.listTrash().single())
        assertEquals("source-report", File(primary, "$TRASH/${saved.id}/data").readText())
    }

    private fun stopWaitingTrash(revoke: Boolean) = runBlocking<Unit> {
        ListingFileIdentity.root = primary
        try {
            val source = original("queued.txt")
            val captured = entry(source)
            assertTrue(captured.identity.isNotBlank())
            whileWaiting(Command.Files(Op.TRASH, listOf(captured))) {
                if (revoke) denyAndRestore() else queue.cancel(queue.rows.value.single().id)
            }
            // Grant changes deliberately suppress old results. Drain with a new authorized job.
            barrier()
            assertEquals("source-queued.txt", source.readText())
            assertEquals(captured.identity, entry(source).identity)
            assertTrue(File(primary, TRASH).listFiles().orEmpty().none { File(it, "data").exists() })
        } finally {
            ListingFileIdentity.root = null
        }
    }

    @Test fun cancellingWhileWaitingPreventsTrash() = stopWaitingTrash(revoke = false)
    @Test fun regrantWhileWaitingCannotResumeTrash() = stopWaitingTrash(revoke = true)
}
