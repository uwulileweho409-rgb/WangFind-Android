package com.wangfind.android.jobs

import com.wangfind.android.WangFind
import com.wangfind.android.model.Op
import com.wangfind.android.ops.FileOps
import com.wangfind.android.ops.TRASH
import com.wangfind.android.ops.stat
import com.wangfind.android.storage.Browser
import java.io.File
import java.io.IOException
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
class RestorePayloadSafetyTest : QueueGrantFixture() {
    private val receipts get() = File(app.filesDir, "recovery")
    private val ops get() = FileOps(listOf(primary, card), receipts)

    private fun replacePayload(data: File): File {
        val before = data.toPath().stat()
        // Keep the old inode alive and copy even the sub-millisecond part of mtime.
        val held = Files.move(data.toPath(), File(temp.root, "held").toPath()).toFile()
        data.writeText("substitute")
        Files.setLastModifiedTime(data.toPath(), before.lastModifiedTime())
        val after = data.toPath().stat()
        assertNotNull(before.fileKey())
        assertNotNull(after.fileKey())
        assertNotEquals(before.fileKey(), after.fileKey())
        assertEquals(before.size(), after.size())
        assertEquals(before.lastModifiedTime(), after.lastModifiedTime())
        return held
    }

    @Test fun missingPrivateReceiptCannotRestoreAReplacementAfterConflict() =
        restoreThroughConflict(legacy = true, replace = true)

    @Test fun intactReceiptCannotRestoreAReplacementAfterConflict() =
        restoreThroughConflict(legacy = false, replace = true)

    @Test fun intactReceiptCanRestoreTheSelectedPayloadUnderANewName() =
        restoreThroughConflict(legacy = false, replace = false)

    private fun restoreThroughConflict(legacy: Boolean, replace: Boolean) = runBlocking {
        val original = File(primary, "report.pdf").apply { writeText("original-1") }
        val client = ops
        val writer = if (legacy) FileOps(listOf(primary, card), temp.newFolder("old-private")) else client
        val id = writer.trash(original).id
        val selected = Browser.trash(client.listTrash().single())
        assertEquals(if (legacy) "lost" else id, selected.identity)
        val slot = File(primary, "$TRASH/$id")
        val data = File(slot, "data")
        val shared = File(slot, "origin.txt")
        val local = File(receipts, "$id.txt")
        val sharedBytes = shared.readBytes()
        assertEquals(!legacy, local.exists())
        original.writeText("existing")
        assertTrue(queue.submit(Command.Files(Op.RESTORE, listOf(selected))))
        val collision = prompt(original.name)
        assertTrue(collision.canRename)
        val held = if (replace) replacePayload(data) else null
        val alternate = File(primary, "restored.pdf")
        val event = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.results.first() }
        }
        queue.resolve(collision, alternate.name)
        val result = event.await()
        assertEquals("existing", original.readText())
        assertNull(queue.retry.value)
        if (held != null) {
            assertTrue("The selected file was replaced during the prompt", result.failed)
            assertNull(result.location)
            assertFalse(alternate.exists())
            assertEquals("original-1", held.readText())
            assertEquals("substitute", data.readText())
            assertArrayEquals(sharedBytes, shared.readBytes())
            if (legacy) assertFalse(local.exists()) else assertArrayEquals(sharedBytes, local.readBytes())
            assertEquals(id, client.listTrash().single().id)
        } else {
            assertFalse(result.message, result.failed)
            assertEquals(alternate, result.location)
            assertEquals("original-1", alternate.readText())
            assertTrue(client.listTrash().isEmpty())
        }
    }

    @Test fun replacingDataInsideTheSelectionCheckCannotRebindTheRestore() {
        val original = File(primary, "report.pdf").apply { writeText("original-1") }
        val client = ops
        val selected = client.trash(original)
        val data = File(primary, "$TRASH/${selected.id}/data")
        val listed = Browser.trash(client.listTrash().single())
        var held: File? = null
        var committed = false
        assertThrows(IOException::class.java) {
            client.restoreConfirmed(selected.id, original.name, primary, { checked ->
                assertEquals(listed, Browser.trash(checked))
                held = replacePayload(data)
            }) { committed = true }
        }
        assertFalse(committed)
        assertFalse(original.exists())
        assertEquals("original-1", requireNotNull(held).readText())
        assertEquals("substitute", data.readText())
        assertEquals(selected.id, client.listTrash().single().id)
    }
}
