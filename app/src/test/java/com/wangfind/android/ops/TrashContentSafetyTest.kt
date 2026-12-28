package com.wangfind.android.ops

import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A writer with an already open file can edit the payload without replacing its inode. */
class TrashContentSafetyTest {
    @get:Rule val temp = TemporaryFolder()
    private val volume by lazy { temp.newFolder("volume").canonicalFile }
    private val card by lazy { temp.newFolder("card").canonicalFile }
    private val receipts by lazy { temp.newFolder("private").canonicalFile }
    private val roots get() = listOf(volume, card)
    private fun reopened() = FileOps(roots, receipts)
    private fun payload(row: TrashEntry) = File(volume, "$TRASH/${row.id}/data")
    private fun original(folder: File, name: String) = File(folder, name).apply { writeText("before") }

    private fun editInPlace(file: File) {
        val before = file.toPath().stat()
        assertEquals("before", file.readText())
        file.writeText("edited")
        Files.setLastModifiedTime(file.toPath(), before.lastModifiedTime())
        assertTrue("same object, size and timestamp", before.matches(file.toPath().stat()))
    }

    @Test fun changedPayloadWithIdenticalMetadataMustBeRestoredInsteadOfPurged() {
        val row = reopened().trash(original(volume, "note.txt"))
        editInPlace(payload(row))
        assertThrows(IOException::class.java) { reopened().purge(row.id) }
        assertEquals("edited", payload(row).readText())
        assertEquals("edited", reopened().restore(row.id).readText())
        assertTrue(reopened().listTrash().isEmpty())
    }

    @Test fun nestedEditIsDetectedBeforeRemovingAnyOtherChild() {
        val folder = Files.createDirectory(volume.toPath().resolve("项目")).toFile()
        val nested = Files.createDirectory(folder.toPath().resolve("资料")).toFile()
        original(nested, "笔记")
        original(folder, "摘要")
        val row = reopened().trash(folder)
        editInPlace(File(payload(row), "资料/笔记"))
        assertThrows(IOException::class.java) { reopened().purge(row.id) }
        val restored = reopened().restore(row.id)
        assertEquals("edited", File(restored, "资料/笔记").readText())
        assertEquals("before", File(restored, "摘要").readText())
    }

    @Test fun anEditDuringConfirmedPurgeStopsBeforeRemovingTheModifiedChild() {
        val folder = Files.createDirectory(volume.toPath().resolve("folder")).toFile()
        original(folder, "one")
        original(folder, "two")
        val row = reopened().trash(folder)
        lateinit var edited: File
        val deleting = FileOps(roots, receipts, progress = {
            if (it.files == 1L) {
                edited = payload(row).listFiles()!!.single()
                editInPlace(edited)
            }
        })
        assertThrows(IOException::class.java) { deleting.purge(row.id) }
        assertEquals("edited", edited.readText())
        val restored = reopened().restore(row.id)
        assertEquals(listOf(edited.name), restored.list()!!.toList())
        assertEquals("edited", File(restored, edited.name).readText())
    }

    @Test fun aCrossVolumeBackupHasIndependentContentProtectionAfterRestart() {
        val source = original(volume, "record.txt")
        val destination = reopened().move(source, card)
        val row = reopened().listTrash().single()
        editInPlace(payload(row))
        assertThrows(IOException::class.java) { reopened().purge(row.id) }
        assertEquals("before", destination.readText())
        assertEquals("edited", reopened().restore(row.id).readText())
        assertEquals("before", destination.readText())
    }
}
