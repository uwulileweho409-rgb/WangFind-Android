package com.wangfind.android.jobs

import com.wangfind.android.WangFind
import com.wangfind.android.model.Op
import com.wangfind.android.ops.FileOps
import com.wangfind.android.ops.TRASH
import com.wangfind.android.storage.Browser
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = WangFind::class)
class RestoreDestinationSafetyTest : QueueGrantFixture() {
    @Test fun aChangedSharedReceiptCannotRedirectARestoreDuringTheConflictPrompt() = runBlocking {
        val expectedParent = Files.createDirectory(primary.toPath().resolve("documents")).toFile()
        val otherParent = Files.createDirectory(primary.toPath().resolve("other")).toFile()
        val file = File(expectedParent, "report.pdf").apply { writeText("selected bytes") }
        val roots = listOf(primary, card)
        // Model a reinstall. The queue has no original private receipt and can only offer recovery.
        val oldClient = FileOps(roots, temp.newFolder("old-private"))
        val row = oldClient.trash(file)
        val activeClient = FileOps(roots, File(app.filesDir, "recovery"))
        val listed = activeClient.listTrash().single()
        assertTrue(listed.metadataMissing)
        assertEquals(file, listed.original)
        file.writeText("existing bytes")
        assertTrue(queue.submit(Command.Files(Op.RESTORE, listOf(Browser.trash(listed)))))
        assertTrue(prompt(file.name).canRename)
        val metadata = File(primary, "$TRASH/${row.id}/origin.txt")
        val next = metadata.readText().replace("documents/report.pdf", "other/report.pdf")
        metadata.writeText(next)
        assertEquals(File(otherParent, file.name), activeClient.listTrash().single().original)
        val event = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.results.first() }
        }
        queue.resolve(queue.collision.value, "restored.pdf")
        val result = event.await()
        assertTrue(otherParent.listFiles()!!.isEmpty())
        assertEquals("existing bytes", file.readText())
        assertFalse(result.failed)
        val restored = File(expectedParent, "restored.pdf")
        assertEquals(restored, result.location)
        assertEquals("selected bytes", restored.readText())
        assertNull(queue.retry.value)
        assertTrue(activeClient.listTrash().isEmpty())
    }
}
