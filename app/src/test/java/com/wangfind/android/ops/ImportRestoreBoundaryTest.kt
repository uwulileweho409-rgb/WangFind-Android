package com.wangfind.android.ops

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A new import and an old recovery record may legitimately refer to the same visible name. */
class ImportRestoreBoundaryTest {
    @get:Rule val temp = TemporaryFolder()
    private val volume by lazy { temp.newFolder("volume").canonicalFile }
    private val privateDir by lazy { temp.newFolder("receipts").canonicalFile }
    private val folder by lazy { Files.createDirectory(volume.toPath().resolve("documents")).toFile() }
    private val target by lazy { File(folder, "报告.txt") }
    private val replacement = "new document".toByteArray()
    private val published = mutableListOf<File>()
    private var closes = 0

    private fun client() = FileOps(listOf(volume), privateDir).onPublished { file, _ -> published.add(file) }

    private fun retireOriginal(): TrashEntry {
        target.writeText("original")
        val row = client().trash(target)
        assertFalse(row.metadataMissing)
        assertEquals("WangFind/5", File(privateDir, row.id + ".txt").readLines().first())
        assertTrue(published.isEmpty())
        return row
    }

    private fun receive(afterClose: () -> Unit = {}, validate: () -> Unit = {}): File {
        val input = object : ByteArrayInputStream(replacement) {
            override fun close() {
                super.close()
                closes++
                assertFalse(target.exists())
                assertTrue(published.isEmpty())
                afterClose()
            }
        }
        return client().importDocument(input, folder, target.name, replacement.size.toLong(), validate)
    }

    private fun recoverAfterAbort(row: TrashEntry) {
        assertEquals(1, closes)
        assertTrue(published.isEmpty())
        assertTrue(folder.listFiles()!!.isEmpty())
        assertEquals(row, client().listTrash().single())
        assertEquals(target, client().restore(row.id))
        assertEquals("original", target.readText())
        assertEquals(listOf(target), published)
        assertTrue(client().listTrash().isEmpty())
    }

    @Test fun aProviderCloseErrorLeavesTheNameFreeForTheOriginal() {
        val row = retireOriginal()
        val error = IOException("synthetic close failure")
        assertSame(error, assertThrows(IOException::class.java) {
            receive(afterClose = { throw error })
        })
        recoverAfterAbort(row)
    }

    @Test fun accessInvalidatedAtCloseStopsBeforePublishingTheNewDocument() {
        val row = retireOriginal()
        var generation = 0
        val validations = mutableListOf<Int>()
        assertThrows(CancellationException::class.java) {
            receive(afterClose = { generation++ }) {
                validations.add(generation)
                if (generation != 0) throw CancellationException()
            }
        }
        assertEquals(listOf(0, 1), validations)
        recoverAfterAbort(row)
    }

    @Test fun anotherWriterAtCloseBlocksBothTheImportAndTheDefaultRestore() {
        val row = retireOriginal()
        assertThrows(FileAlreadyExistsException::class.java) {
            receive(afterClose = { target.writeText("other writer") })
        }
        assertEquals(1, closes)
        assertThrows(FileAlreadyExistsException::class.java) { client().restore(row.id) }
        assertTrue(published.isEmpty())
        assertEquals(listOf(target), folder.listFiles()!!.toList())
        assertEquals("other writer", target.readText())
        val restored = client().restore(row.id, "恢复.txt", folder)
        assertEquals("original", restored.readText())
        assertEquals("other writer", target.readText())
        assertEquals(listOf(restored), published)
        assertTrue(client().listTrash().isEmpty())
    }

    @Test fun permanentlyDeletingTheOldRecordCannotDeleteTheNewImport() {
        val row = retireOriginal()
        assertEquals(target, receive())
        assertEquals(1, closes)
        val before = target.toPath().stat()
        client().purge(row.id)
        assertTrue(before.matches(target.toPath().stat()))
        assertArrayEquals(replacement, target.readBytes())
        assertEquals(listOf(target), published)
        assertTrue(client().listTrash().isEmpty())
    }
}
