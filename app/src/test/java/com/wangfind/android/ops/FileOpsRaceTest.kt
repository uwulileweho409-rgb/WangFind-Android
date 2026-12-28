package com.wangfind.android.ops

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Independent concurrency checks. Each callback simulates one external change at
 * a defined operation boundary. Fixtures exist only inside this test's new tree.
 */
class FileOpsRaceTest {
    private val temp = Files.createTempDirectory("wf-operation-races-").toRealPath()
    private val a = Files.createDirectory(temp.resolve("a")).toFile()
    private val b = Files.createDirectory(temp.resolve("b")).toFile()
    private val privateDir = Files.createDirectory(temp.resolve("private")).toFile()
    private val roots = listOf(a, b)
    private val ops = FileOps(roots, privateDir)

    private fun file(parent: File, name: String, data: String): File =
        File(parent, name).apply { writeText(data) }

    private fun transfer(from: File, to: File) {
        Files.move(from.toPath(), to.toPath())
    }

    private fun output(): File {
        val dir = b.listFiles()!!.single { it.name.startsWith(WORK) }
        return File(dir, "output").also { check(it.isFile) }
    }

    @After fun cleanup() {
        Files.walkFileTree(temp, object : SimpleFileVisitor<Path>() {
            override fun visitFile(path: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.delete(path)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.delete(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }

    @Test fun batchRejectsAChangedLaterSourceAndRollsBackTheFirst() {
        val first = file(a, "first", "original first")
        val second = file(a, "second", "original second")
        val saved = File(a, "second-original")
        var changed = false
        val client = FileOps(roots, privateDir, progress = {
            if (it.files == 1L && !changed) {
                changed = true
                transfer(second, saved)
                second.writeText("new occupant")
            }
        })
        val result = runCatching {
            client.batchRename(linkedMapOf(first to "first-new", second to "second-new"))
        }
        assertTrue(changed)
        assertTrue("a replaced input cannot be renamed", result.exceptionOrNull() is IOException)
        assertEquals("original first", first.readText())
        assertEquals("original second", saved.readText())
        assertEquals("new occupant", second.readText())
        assertFalse(File(a, "first-new").exists())
        assertFalse(File(a, "second-new").exists())
    }

    @Test fun missingPublishedDestinationKeepsTheSourceInPlace() {
        val source = file(a, "data", "only copy")
        val destination = File(b, source.name)
        val saved = File(b, "moved-out")
        var changed = false
        val client = FileOps(roots, privateDir, cancelled = {
            if (!changed && destination.isFile) {
                changed = true
                transfer(destination, saved)
            }
            false
        })
        val result = runCatching { client.move(source, b) }
        assertTrue("the destination was published", changed)
        assertTrue("moving a now-missing copy must stop", result.exceptionOrNull() is IOException)
        assertEquals("only copy", source.readText())
        assertEquals("only copy", saved.readText())
        assertTrue(ops.listTrash().isEmpty())
    }

    @Test fun interruptedStagingNeverErasesAnUnrelatedReplacement() {
        val source = file(a, "source", "original")
        val foreign = file(b, "external-owner", "unrelated")
        val saved = File(b, "original-part")
        var stop = false
        lateinit var swapped: File
        val client = FileOps(roots, privateDir, progress = {
            if (!stop && it.bytes > 0 && it.files == 0L) {
                swapped = output()
                transfer(swapped, saved)
                transfer(foreign, swapped)
                stop = true
            }
        }, cancelled = { stop })
        assertThrows(CancellationException::class.java) { client.copy(source, b) }
        assertTrue(stop)
        assertTrue("the replacement does not belong to this operation", swapped.isFile)
        assertEquals("unrelated", swapped.readText())
        assertEquals("original", source.readText())
        assertTrue(saved.isFile)
        assertFalse(File(b, source.name).exists())
    }

    @Test fun aModifiedVerifiedCopyMustNotBePublished() {
        val source = file(a, "data", "expected")
        var changed = false
        val client = FileOps(roots, privateDir, progress = {
            if (!changed && it.files == 1L) {
                output().appendText("external write")
                changed = true
            }
        })
        val result = runCatching { client.copy(source, b) }
        assertTrue(changed)
        assertTrue("the staged bytes changed after verification", result.exceptionOrNull() is IOException)
        assertEquals("expected", source.readText())
        assertFalse(File(b, source.name).exists())
    }

    @Test fun nestedRootCannotReauthorizeAnAndroidPrivateSubtree() {
        val nested = Files.createDirectories(a.toPath().resolve("Android/data/test.app")).toFile()
        val sentinel = file(nested, "keep", "original")
        assertThrows(IOException::class.java) {
            FileOps(listOf(a, nested), privateDir).create(nested, "unexpected", false)
        }
        assertEquals("original", sentinel.readText())
        assertEquals(listOf("keep"), nested.list()!!.toList())
    }

    @Test fun receiptsMustNotFollowAnAncestorSymlinkIntoSharedStorage() {
        val source = file(a, "keep", "private receipt")
        val link = Files.createSymbolicLink(temp.resolve("alias"), a.toPath())
        val receipts = link.resolve("receipts").toFile()
        assertThrows(IOException::class.java) {
            FileOps(roots, receipts).trash(source)
        }
        assertFalse(File(a, "receipts").exists())
        assertEquals("private receipt", source.readText())
        assertTrue(ops.listTrash().isEmpty())
    }

    @Test fun permanentDeleteRejectsAnUnrecognizedPayloadButRecoveryRemainsPossible() {
        val row = ops.trash(file(a, "item", "old"))
        val payload = File(a, "$TRASH/${row.id}/data")
        val original = File(a, "out-of-band-original")
        transfer(payload, original)
        payload.writeText("different data, different length")
        assertThrows(IOException::class.java) { ops.purge(row.id) }
        assertEquals("old", original.readText())
        assertEquals("different data, different length", payload.readText())
        val recovered = ops.restore(row.id, "recover-launch")
        assertEquals("different data, different length", recovered.readText())
    }

    @Test fun duplicateVolumeSlotsNeverSelectAnArbitraryPayload() {
        val row = ops.trash(file(a, "report", "original"))
        val slot = File(a, "$TRASH/${row.id}")
        val clone = Files.createDirectories(b.toPath().resolve("$TRASH/${row.id}")).toFile()
        file(clone, "origin.txt", File(slot, "origin.txt").readText())
        file(clone, "data", "other...")
        assertThrows(IOException::class.java) { ops.restore(row.id) }
        assertThrows(IOException::class.java) { ops.purge(row.id) }
        assertEquals("original", File(slot, "data").readText())
        assertEquals("other...", File(clone, "data").readText())
    }

    @Test fun replacedArchiveAndEquivalentUnicodeNamesNeverPublishPartialTrees() {
        val archive = File(a, "bundle.zip")
        fun zip(vararg items: String) {
            ZipOutputStream(archive.outputStream()).use { stream ->
                for (item in items) {
                    stream.putNextEntry(ZipEntry(item))
                    stream.write("synthetic".toByteArray())
                    stream.closeEntry()
                }
            }
        }
        zip("café.txt", "cafe\u0301.txt")
        assertThrows(IOException::class.java) { ops.unzip(archive, b) }
        assertTrue(b.listFiles()!!.isEmpty())
        zip("first.txt", "second.txt")
        var changed = false
        val client = FileOps(roots, privateDir, progress = {
            if (!changed && it.files == 1L) {
                changed = true
                transfer(archive, File(a, "previous.zip"))
                zip("replacement.txt")
            }
        })
        assertThrows(IOException::class.java) { client.unzip(archive, b) }
        assertTrue(changed)
        assertTrue(b.listFiles()!!.isEmpty())
        assertEquals("replacement.txt", ops.listArchive(archive).single().path)
    }

    @Test fun aSameLengthWriteAfterPublicationCannotRetireTheSource() {
        val source = file(a, "report", "12345678")
        val delivered = File(b, source.name)
        var changed = false
        val client = FileOps(roots, privateDir, cancelled = {
            if (!changed && delivered.isFile) {
                changed = true
                val stamp = Files.getLastModifiedTime(delivered.toPath())
                delivered.writeText("abcdefgh")
                Files.setLastModifiedTime(delivered.toPath(), stamp)
            }
            false
        })
        assertThrows(IOException::class.java) { client.move(source, b) }
        assertTrue(changed)
        assertEquals("12345678", source.readText())
        assertEquals("abcdefgh", delivered.readText())
        assertTrue(ops.listTrash().isEmpty())
    }

    @Test fun equalSizeChildSwapsInTrashRequireRecoveryBeforePermanentDeletion() {
        val folder = Files.createDirectory(a.toPath().resolve("资料")).toFile()
        file(folder, "report", "1234")
        val row = ops.trash(folder)
        val child = File(a, "$TRASH/${row.id}/data/report")
        val saved = File(a, "saved")
        val stamp = Files.getLastModifiedTime(child.toPath())
        transfer(child, saved)
        child.writeText("abcd")
        Files.setLastModifiedTime(child.toPath(), stamp)
        assertThrows(IOException::class.java) { ops.purge(row.id) }
        assertEquals("1234", saved.readText())
        assertEquals("abcd", child.readText())
        val recovered = ops.restore(row.id)
        assertEquals("abcd", File(recovered, "report").readText())
    }

    @Test fun anAddedZeroByteChildCannotBeSweptUpByPurge() {
        val folder = Files.createDirectory(a.toPath().resolve("資料")).toFile()
        file(folder, "known", "content")
        val row = ops.trash(folder)
        val payload = File(a, "$TRASH/${row.id}/data")
        val newcomer = file(payload, "added", "")
        assertThrows(IOException::class.java) { ops.purge(row.id) }
        assertTrue(newcomer.isFile)
        assertEquals("content", File(payload, "known").readText())
        val recovered = ops.restore(row.id)
        assertTrue(File(recovered, "added").isFile)
    }

    @Test fun sharedReceiptAlonePermitsRecoveryButNotDestruction() {
        val row = ops.trash(file(a, "safe", "original"))
        val privateRecords = privateDir.listFiles()!!.filter { it.name.startsWith(row.id) }
        assertTrue(privateRecords.isNotEmpty())
        privateRecords.forEach { Files.delete(it.toPath()) }
        assertThrows(IOException::class.java) { ops.purge(row.id) }
        assertEquals("original", File(a, "$TRASH/${row.id}/data").readText())
        assertEquals("original", ops.restore(row.id).readText())
    }
}
