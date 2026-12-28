package com.wangfind.android.ops

import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Simulated write failures and cooperative stops. No real filesystem is filled or disconnected. */
class WriteFaultBoundaryTest {
    @get:Rule val temp = TemporaryFolder()
    private val first by lazy { temp.newFolder("volume").canonicalFile }
    private val second by lazy { temp.newFolder("card").canonicalFile }
    private val privateDir by lazy { temp.newFolder("private").canonicalFile }
    private val roots get() = listOf(first, second)
    private val input by lazy { File(first, "source.bin").apply { writeBytes(expected) } }
    private val expected = ByteArray(256 * 1024 + 5) { (it * 13).toByte() }
    private val published = mutableListOf<File>()
    private fun FileOps.observe() = onPublished { file, _ -> published.add(file) }
    private fun noSpace() = FileSystemException("synthetic", null, "No space left on device")

    @Test fun writeFailureAfterPreparingRecoveryRecordsLeavesBothVerifiedCopies() {
        val target = File(second, input.name)
        var fault = false
        val client = FileOps(roots, privateDir, cancelled = {
            val slot = File(first, TRASH).listFiles()?.singleOrNull()
            if (!fault && slot != null && File(slot, "origin.txt").isFile &&
                File(privateDir, slot.name + ".txt").isFile && !File(slot, "data").exists()) {
                assertTrue(target.isFile)
                fault = true
                throw noSpace()
            }
            false
        }).observe()
        val failure = assertThrows(PublishedMoveException::class.java) { client.move(input, second) }
        assertTrue(fault)
        assertTrue(failure.cause is FileSystemException)
        assertEquals(target, failure.destination)
        assertTrue(published.isEmpty())
        val after = FileOps(roots, privateDir)
        assertTrue(after.listTrash().isEmpty())
        assertThrows(FileAlreadyExistsException::class.java) { after.move(input, second) }
        assertArrayEquals(expected, target.readBytes())
        assertArrayEquals(expected, input.readBytes())
        assertTrue(privateDir.listFiles()!!.isEmpty())
        assertTrue(File(first, TRASH).listFiles()!!.isEmpty())
    }

    @Test fun spaceFailureAfterTheLastZipEntryStillSuppressesTheArchiveAndNotifications() {
        val secondInput = File(first, "next.bin").apply { writeBytes(expected) }
        val unrelated = File(second, "existing.zip").apply { writeText("untouched") }
        val client = FileOps(roots, privateDir, progress = { if (it.files == 2L) throw noSpace() }).observe()
        assertThrows(FileSystemException::class.java) {
            client.zip(listOf(input, secondInput), second, "bundle.zip")
        }
        assertArrayEquals(expected, input.readBytes())
        assertArrayEquals(expected, secondInput.readBytes())
        assertEquals(listOf(unrelated), second.listFiles()!!.toList())
        assertEquals("untouched", unrelated.readText())
        assertTrue(published.isEmpty())
        val after = FileOps(roots, privateDir)
        val archived = after.zip(listOf(input, secondInput), second, "bundle.zip")
        val verified = after.unzip(archived, second, "checked")
        assertArrayEquals(expected, File(verified, input.name).readBytes())
        assertArrayEquals(expected, File(verified, secondInput.name).readBytes())
    }

    @Test fun journalUnavailableWithALargeSelectionStopsBeforeAnySourceIsRetired() {
        val folder = Files.createDirectory(first.toPath().resolve("batch")).toFile()
        val files = List(270) { i -> File(folder, "item-$i").apply { writeText("data-$i") } }
        val unavailable = temp.newFile("receipts-occupied").apply { writeText("keep") }
        var copied = 0L
        val client = FileOps(roots, unavailable, progress = { copied = it.files }).observe()
        assertThrows(IOException::class.java) { client.move(folder, second) }
        assertTrue(copied >= 256L)
        assertFalse(File(second, folder.name).exists())
        assertTrue(second.listFiles()!!.all { it.name.startsWith(WORK) })
        assertTrue(published.isEmpty())
        assertTrue(client.listTrash().isEmpty())
        assertEquals("keep", unavailable.readText())
        files.forEachIndexed { i, file -> assertEquals("data-$i", file.readText()) }
    }

    @Test fun cancellationAfterAConfirmedPartialPurgeLeavesRemainingFilesRestorable() {
        val folder = Files.createDirectory(first.toPath().resolve("batch")).toFile()
        repeat(3) { i -> File(folder, "child-$i").writeText("child-$i") }
        val row = FileOps(roots, privateDir).trash(folder)
        var removed: String? = null
        val client = FileOps(roots, privateDir,
            progress = { if (it.files == 1L) removed = it.name }, cancelled = { removed != null })
        assertThrows(CancellationException::class.java) { client.purge(row.id) }
        assertNotNull(removed)
        val after = FileOps(roots, privateDir)
        assertThrows(IOException::class.java) { after.purge(row.id) }
        val restored = after.restore(row.id)
        assertEquals((0..2).map { "child-$it" }.filterNot { it == removed }.toSet(), restored.list()!!.toSet())
        restored.listFiles()!!.forEach { assertEquals(it.name, it.readText()) }
    }
}
