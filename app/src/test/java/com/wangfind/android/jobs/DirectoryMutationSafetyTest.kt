package com.wangfind.android.jobs

import com.wangfind.android.WangFind
import com.wangfind.android.model.Op
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Selecting a parent must confer no more access to incomplete bytes than selecting the file. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = WangFind::class)
class DirectoryMutationSafetyTest : QueueGrantFixture() {
    private val selected by lazy { Files.createDirectory(primary.toPath().resolve("论文")).toFile() }
    private val inner by lazy { Files.createDirectory(selected.toPath().resolve("资料")).toFile() }
    private val complete by lazy { File(inner, "正文.txt").apply { writeText("complete") } }
    private val partial by lazy { File(inner, "附录.pdf.part").apply { writeText("partial") } }

    private suspend fun result(start: () -> Unit): OpResult = coroutineScope {
        val event = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.results.first() }
        }
        start()
        event.await().also {
            assertNull(queue.collision.value)
            assertNull(queue.retry.value)
        }
    }

    private suspend fun rejectTree(op: Op, name: String = "", destination: File? = null) {
        assertTrue(complete.isFile && partial.isFile)
        assertFalse(app.index.hasWaitingChild(selected.path))
        val command = Command.Files(op, listOf(entry(selected)), name, destination)
        val denied = result { assertTrue(queue.submit(command)) }
        assertTrue(denied.failed)
        assertNull(denied.location)
        assertTrue(denied.recover.isEmpty())
        assertEquals("complete", complete.readText())
        assertEquals("partial", partial.readText())
        assertEquals(listOf(selected), primary.listFiles()!!.toList())
        assertTrue(card.listFiles()!!.isEmpty())
    }

    @Test fun zipCannotExposeUnindexedPartialBytesUnderACompleteName() = runBlocking {
        rejectTree(Op.ZIP, "archive.zip")
    }

    @Test fun aSameVolumeRenameMustLeaveTheDownloadingDirectoryInPlace() = runBlocking {
        rejectTree(Op.RENAME, "new-directory")
    }

    @Test fun anUnindexedPartialFileStopsCrossVolumeRetirement() = runBlocking {
        rejectTree(Op.CUT, destination = card)
    }

    @Test fun anUnindexedPartialFileStopsTrashBeforeReceiptCreation() = runBlocking {
        rejectTree(Op.TRASH)
    }

    @Test fun movingIntoAnIgnoredAncestorRetiresSearchResultsButPreservesBytes() = runBlocking {
        val original = original("论文.pdf")
        val nested = File(primary, "跳过/归档").also { check(it.mkdirs()) }
        app.options.ignored = listOf("跳过")
        val row = entry(original)
        val batch = app.index.begin(primary.path, true)
        app.index.upsert(batch, listOf(row))
        app.index.finishDirectory(batch, primary.path)
        app.index.finish(batch, true)
        assertNotNull(app.index.get(original.path))
        val command = Command.Files(Op.CUT, listOf(row), destination = nested)
        val completed = result { assertTrue(queue.submit(command)) }
        val target = File(nested, original.name)
        assertFalse(completed.failed)
        assertEquals(target, completed.location)
        assertFalse(original.exists())
        assertEquals("source-论文.pdf", target.readText())
        assertNull(app.index.get(original.path))
        assertNull(app.index.get(target.path))
    }

    @Test fun conflictResolutionRechecksNewChildrenAndAllowsACleanLaterRequest() = runBlocking {
        assertTrue(complete.isFile)
        val existing = File(card, selected.name).apply { writeText("earlier") }
        val command = Command.Files(Op.COPY, listOf(entry(selected)), destination = card)
        assertTrue(queue.submit(command))
        assertTrue(prompt(selected.name).canRename)
        // Only a nested directory changes. Neither the selected folder nor its identity changes.
        assertTrue(partial.isFile)
        val denied = result { queue.resolve(queue.collision.value, "alternative") }
        assertTrue(denied.failed)
        assertNull(denied.location)
        assertEquals(listOf(existing), card.listFiles()!!.toList())
        assertEquals("earlier", existing.readText())
        assertEquals("partial", partial.readText())
        Files.move(partial.toPath(), inner.toPath().resolve("附录.pdf"))
        val accepted = result { assertTrue(queue.submit(command.copy(name = "retry"))) }
        assertFalse(accepted.failed)
        assertEquals(File(card, "retry"), accepted.location)
        assertEquals("complete", File(card, "retry/资料/正文.txt").readText())
        assertEquals("partial", File(card, "retry/资料/附录.pdf").readText())
        assertEquals("earlier", existing.readText())
    }
}
