package com.wangfind.android.jobs

import com.wangfind.android.WangFind
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Op
import com.wangfind.android.ops.TRASH
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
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

/** Assert the actual queue message, disk outcome and receipt pair, not just the engine exception. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = WangFind::class)
class Dev14ArchiveFeedbackTest : QueueGrantFixture() {
    private suspend fun submit(
        command: Command.Files, conflict: String? = null, alternate: String? = null
    ): OpResult = withTimeout(15_000) {
        coroutineScope {
            val next = async(start = CoroutineStart.UNDISPATCHED) { queue.results.first() }
            assertTrue(queue.submit(command))
            if (conflict != null) {
                val shown = prompt(conflict)
                assertTrue(shown.canRename)
                assertTrue(queue.resolve(shown, alternate))
            }
            next.await().also { result ->
                val row = queue.rows.value.first()
                assertFalse(row.running)
                assertEquals(result.message, row.status)
                assertNull(queue.collision.value)
            }
        }
    }

    private fun folder(name: String) = Files.createDirectory(primary.toPath().resolve(name)).toFile()

    @Test fun duplicateBasenamesExplainWhyCrossDirectoryZipWasRejected() = runBlocking {
        val a = File(folder("A"), "report.pdf").apply { writeText("selected A") }
        val b = File(folder("B"), "report.pdf").apply { writeText("selected B") }
        val result = submit(Command.Files(Op.ZIP, listOf(entry(a), entry(b)), "归档.zip"))
        assertTrue(result.failed)
        assertNull(result.location)
        assertEquals("selected A", a.readText())
        assertEquals("selected B", b.readText())
        assertEquals(listOf(a), a.parentFile!!.listFiles()!!.toList())
        assertEquals(listOf(b), b.parentFile!!.listFiles()!!.toList())
        assertEquals("ZIP 内包含同名或冲突条目", result.message)
    }

    @Test fun aTruncatedZipExplainsTheDamageWithoutPublishingAPartialFolder() = runBlocking {
        val input = File(primary, "sample.zip")
        ZipOutputStream(input.outputStream()).use { out ->
            out.putNextEntry(ZipEntry("good.txt"))
            out.write("fixture".toByteArray())
            out.closeEntry()
        }
        val truncated = input.readBytes().dropLast(1).toByteArray()
        input.writeBytes(truncated)
        val result = submit(Command.Files(Op.UNZIP, listOf(entry(input)), "解压结果"))
        assertTrue(result.failed)
        assertNull(result.location)
        assertEquals(listOf(input), primary.listFiles()!!.toList())
        assertArrayEquals(truncated, input.readBytes())
        assertEquals("ZIP 文件不完整", result.message)
    }

    @Test fun distinctBasenamesRoundTripAndExtractionConflictKeepsTheOlderDirectory() = runBlocking {
        val left = folder("left")
        val a = File(left, "毕业设计 #1.txt").apply { writeText("selected A") }
        val b = File(folder("right"), "empty.txt").apply { assertTrue(createNewFile()) }
        val created = submit(Command.Files(Op.ZIP, listOf(entry(a), entry(b)), "资料.zip"))
        assertFalse(created.message, created.failed)
        val zip = File(left, "资料.zip")
        assertEquals(zip, created.location)
        val original = zip.readBytes()
        ZipFile(zip).use { packed ->
            assertEquals(2, packed.size())
            listOf(a, b).forEach { file ->
                packed.getInputStream(packed.getEntry(file.name)).use { input ->
                    assertArrayEquals(file.readBytes(), input.readBytes())
                }
            }
        }
        val occupied = Files.createDirectory(left.toPath().resolve("资料")).toFile()
        val marker = File(occupied, "保留").apply { writeText("unchanged") }
        val read = submit(Command.Files(Op.UNZIP, listOf(entry(zip)), "资料"), "资料", "已展开")
        val output = File(left, "已展开")
        assertFalse(read.message, read.failed)
        assertEquals(output, read.location)
        assertEquals(setOf(a.name, b.name), output.list()!!.toSet())
        assertEquals("selected A", File(output, a.name).readText())
        assertArrayEquals(byteArrayOf(), File(output, b.name).readBytes())
        assertArrayEquals(original, zip.readBytes())
        assertEquals("unchanged", marker.readText())
        assertEquals(listOf(marker), occupied.listFiles()!!.toList())
        assertEquals("selected A", a.readText())
        assertArrayEquals(byteArrayOf(), b.readBytes())
    }

    private suspend fun orphaned(): Entry {
        val dir = folder("documents")
        val source = File(dir, "notes.txt").apply { writeText("recover this") }
        val result = submit(Command.Files(Op.TRASH, listOf(entry(source))))
        assertFalse(result.message, result.failed)
        assertFalse(source.exists())
        val row = result.recover.single()
        assertEquals(source.path, row.evidence)
        assertEquals(row.path, row.identity)
        Files.move(dir.toPath(), primary.toPath().resolve("renamed"))
        return row
    }

    private fun local(row: Entry) = File(app.filesDir, "recovery/${row.path}.txt")
    private fun slot(row: Entry) = File(primary, "$TRASH/${row.path}")
    private fun retained(row: Entry, receipt: ByteArray) {
        assertFalse(File(primary, "documents").exists())
        assertTrue(File(primary, "renamed").list()!!.isEmpty())
        assertEquals("recover this", File(slot(row), "data").readText())
        assertArrayEquals(receipt, File(slot(row), "origin.txt").readBytes())
        assertArrayEquals(receipt, local(row).readBytes())
    }

    @Test fun missingOriginalParentCannotSilentlyRedirectOrDiscardARecovery() = runBlocking {
        val row = orphaned()
        val receipt = local(row).readBytes()
        val denied = submit(Command.Files(Op.RESTORE, listOf(row)))
        assertTrue(denied.failed)
        assertNull(denied.location)
        assertFalse(File(primary, row.name).exists())
        retained(row, receipt)
    }

    @Test fun explicitRecoveryStaysOnItsOwnVolumeAndRequiresANewNameWhenOccupied() = runBlocking {
        val row = orphaned()
        val receipt = local(row).readBytes()
        val wrong = submit(Command.Files(Op.RESTORE, listOf(row), destination = card))
        assertTrue(wrong.failed)
        assertNull(wrong.location)
        assertTrue(card.list()!!.isEmpty())
        retained(row, receipt)
        val chosen = folder("chosen")
        val original = File(chosen, row.name).apply { writeText("do not replace") }
        val restored = submit(Command.Files(Op.RESTORE, listOf(row), destination = chosen),
            row.name, "还原.txt")
        assertFalse(restored.message, restored.failed)
        val recovered = File(chosen, "还原.txt")
        assertEquals(recovered, restored.location)
        assertEquals("recover this", recovered.readText())
        assertEquals("do not replace", original.readText())
        assertEquals(setOf(original, recovered), chosen.listFiles()!!.toSet())
        assertFalse(slot(row).exists())
        assertFalse(local(row).exists())
    }
}
