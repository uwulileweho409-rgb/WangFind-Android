package com.wangfind.android.ops

import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PublicationRecoveryTest {
    @get:Rule val temp = TemporaryFolder()
    private val first by lazy { temp.newFolder("internal").canonicalFile }
    private val second by lazy { temp.newFolder("card").canonicalFile }
    private val receipts by lazy { temp.newFolder("receipts").canonicalFile }
    private val roots get() = listOf(first, second)
    private val bytes = ByteArray(320 * 1024 + 17) { (it * 17).toByte() }

    private fun file(name: String) = File(first, name).apply { writeBytes(bytes) }

    private fun zip() = File(first, "input.zip").apply {
        ZipOutputStream(outputStream()).use { zip ->
            for (name in listOf("first.bin", "folder/second.bin")) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }

    @Test fun recoveryDirectoryConflictAfterPublicationIsNeverReportedAsANameCollision() {
        val unavailable = temp.newFile("blocked-receipts").apply { writeText("foreign") }
        val client = FileOps(roots, unavailable)
        val original = file("report.bin")
        val error = assertThrows(IOException::class.java) { client.move(original, second) }
        assertArrayEquals(bytes, original.readBytes())
        assertArrayEquals(bytes, File(second, original.name).readBytes())
        assertEquals("foreign", unavailable.readText())
        assertTrue(client.listTrash().isEmpty())
        assertFalse(error is FileAlreadyExistsException)
        assertTrue(error.message.orEmpty().contains("目标"))
        assertTrue(error.message.orEmpty().contains("原位置"))
        assertTrue(error.cause is FileAlreadyExistsException)
    }

    @Test fun stoppingOnlyAfterPublicationExplainsBothLocationsWithoutReplayingTheMove() {
        val original = file("report.bin")
        val target = File(second, original.name)
        val client = FileOps(roots, receipts, cancelled = { target.isFile })
        val failure = assertThrows(CancellationException::class.java) { client.move(original, second) }
        assertArrayEquals(bytes, original.readBytes())
        assertArrayEquals(bytes, target.readBytes())
        assertTrue(failure.message.orEmpty().contains("目标"))
        assertTrue(failure.message.orEmpty().contains("原位置"))
        assertTrue(failure.cause is CancellationException)
    }

    @Test fun aRealDestinationCollisionStillOccursBeforePublication() {
        val original = file("report.bin")
        val destination = File(second, original.name).apply { writeText("existing") }
        val client = FileOps(roots, receipts)
        assertThrows(FileAlreadyExistsException::class.java) { client.move(original, second) }
        assertArrayEquals(bytes, original.readBytes())
        assertEquals("existing", destination.readText())
        assertTrue(client.listTrash().isEmpty())
    }

    @Test fun outOfSpaceFaultAtWriteProgressPreservesTheSourceAndCleansOwnedStaging() {
        val original = file("large.bin")
        var observed = false
        val interrupted = FileOps(roots, receipts, progress = { p ->
            if (p.bytes > 0 && p.files == 0L) {
                observed = true
                throw FileSystemException("synthetic-output", null, "No space left on device")
            }
        })
        assertThrows(FileSystemException::class.java) { interrupted.move(original, second) }
        assertTrue(observed)
        assertArrayEquals(bytes, original.readBytes())
        assertTrue(second.listFiles()!!.isEmpty())
        assertTrue(interrupted.listTrash().isEmpty())
        assertArrayEquals(bytes, FileOps(roots, receipts).move(original, second).readBytes())
    }

    @Test fun unzipChecksFreeSpaceAcrossEntriesAndRollsBackARealFirstWrite() {
        val archive = zip()
        val original = archive.readBytes()
        // Leave capacity for exactly one entry above the normal safety reserve.
        val limited = object : File(second.path) {
            override fun getUsableSpace(): Long = 8L * 1024 * 1024 + bytes.size
        }
        var completed = 0L
        val client = FileOps(roots, receipts, progress = { p -> completed = p.files })
        assertThrows(IOException::class.java) { client.unzip(archive, limited, "out") }
        assertEquals(1L, completed)
        assertArrayEquals(original, archive.readBytes())
        assertTrue(second.listFiles()!!.isEmpty())
        val output = client.unzip(archive, second, "out")
        assertArrayEquals(bytes, File(output, "first.bin").readBytes())
        assertArrayEquals(bytes, File(output, "folder/second.bin").readBytes())
    }

    @Test fun cancelledZipCreationAndExtractionDoNotPublishPartialResults() {
        val original = file("first.bin")
        val archive = zip()
        val expected = archive.readBytes()
        for (extract in listOf(false, true)) {
            var stop = false
            val ops = FileOps(roots, receipts, progress = { if (it.files == 1L) stop = true }, cancelled = { stop })
            assertThrows(CancellationException::class.java) {
                if (extract) ops.unzip(archive, second, "out")
                else ops.zip(listOf(original, archive), second, "out.zip")
            }
            assertTrue(stop)
            assertTrue(second.listFiles()!!.isEmpty())
            assertArrayEquals(bytes, original.readBytes())
            assertArrayEquals(expected, archive.readBytes())
        }
    }

    @Test fun zipCannotSilentlyIncludeAChangedLaterSelectionWithTheSameName() {
        val firstFile = file("first.bin")
        val nextFile = file("second.bin")
        val saved = File(first, "before.bin")
        val time = Files.getLastModifiedTime(nextFile.toPath())
        val different = bytes.copyOf().apply { this[0] = 99 }
        var changed = false
        val packing = FileOps(roots, receipts, progress = {
            if (!changed && it.files == 1L) {
                changed = true
                Files.move(nextFile.toPath(), saved.toPath())
                nextFile.writeBytes(different)
                Files.setLastModifiedTime(nextFile.toPath(), time)
            }
        })
        assertThrows(IOException::class.java) {
            packing.zip(listOf(firstFile, nextFile), second, "selected.zip")
        }
        assertTrue(changed)
        assertArrayEquals(bytes, saved.readBytes())
        assertArrayEquals(different, nextFile.readBytes())
        assertArrayEquals(bytes, firstFile.readBytes())
        assertTrue(second.listFiles()!!.isEmpty())
    }

    @Test fun sameLengthEditWithRestoredTimeDuringPackCannotMasqueradeAsTheSelectedBytes() {
        val original = file("first.bin")
        val prior = Files.getLastModifiedTime(original.toPath())
        val changedBytes = bytes.copyOf().apply { this[lastIndex] = 42 }
        var changed = false
        val packing = FileOps(roots, receipts, progress = {
            if (!changed && it.files == 1L) {
                changed = true
                original.writeBytes(changedBytes)
                Files.setLastModifiedTime(original.toPath(), prior)
            }
        })
        assertThrows(IOException::class.java) { packing.zip(listOf(original), second, "result") }
        assertTrue(changed)
        assertArrayEquals(changedBytes, original.readBytes())
        assertTrue(second.listFiles()!!.isEmpty())
    }

    @Test fun aNestedSelectionCannotGrowAfterAnotherEntryWasWritten() {
        val original = file("first.bin")
        val nested = Files.createDirectory(first.toPath().resolve("chosen")).toFile()
        val unselected = File(nested, "new.txt")
        var changed = false
        val packing = FileOps(roots, receipts, progress = {
            if (!changed && it.files == 1L) {
                changed = true
                unselected.writeText("later")
            }
        })
        assertThrows(IOException::class.java) { packing.zip(listOf(original, nested), second, "chosen") }
        assertTrue(changed)
        assertEquals("later", unselected.readText())
        assertTrue(second.listFiles()!!.isEmpty())
    }

    @Test fun changedEarlierInputCannotBePublishedAsACurrentSnapshot() {
        val original = file("first.bin")
        val nextFile = file("second.bin")
        var changed = false
        val packing = FileOps(roots, receipts, progress = {
            if (!changed && it.files == 1L) {
                changed = true
                original.appendText("later edit")
            }
        })
        assertThrows(IOException::class.java) { packing.zip(listOf(original, nextFile), second, "result") }
        assertTrue(changed)
        assertEquals(bytes.size + 10L, original.length())
        assertArrayEquals(bytes, nextFile.readBytes())
        assertTrue(second.listFiles()!!.isEmpty())
    }
}
