package com.wangfind.android.ops

import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DestinationIdentityTest {
    @get:Rule val temp = TemporaryFolder()
    private val first by lazy { temp.newFolder("primary").canonicalFile }
    private val second by lazy { temp.newFolder("secondary").canonicalFile }
    private val receipts by lazy { temp.newFolder("private").canonicalFile }
    private val dest by lazy { Files.createDirectory(second.toPath().resolve("dest")).toFile() }
    private val source by lazy { File(first, "source").apply { writeText("original") } }
    private fun client(progress: (OpProgress) -> Unit = {}, cancelled: () -> Boolean = { false }) =
        FileOps(listOf(first, second), receipts, progress, cancelled)

    private fun replaceDirectory(dir: File, keep: File? = null): File {
        val old = Files.move(dir.toPath(), temp.root.toPath().resolve("detached")).toFile()
        Files.createDirectory(dir.toPath())
        if (keep != null) {
            require(keep.parentFile == dir)
            Files.move(File(old, keep.name).toPath(), keep.toPath())
        }
        File(dir, "sentinel").writeText("foreign")
        return old
    }

    private fun workspace() = dest.listFiles()!!.single { it.name.startsWith(WORK) }

    @Test fun swappedDestinationKeepingTheOriginalWorkspaceCannotReceiveACopy() {
        val copy = client(progress = {
            if (it.files == 1L) replaceDirectory(dest, workspace())
        })
        assertThrows(IOException::class.java) { copy.copy(source, dest) }
        assertEquals("original", source.readText())
        assertEquals("foreign", File(dest, "sentinel").readText())
        assertFalse(File(dest, source.name).exists())
    }

    @Test fun reusedMountKeepingTheEntireDestinationFolderCannotReceiveACopy() {
        val copy = client(progress = {
            if (it.files == 1L) replaceDirectory(second, dest)
        })
        assertThrows(IOException::class.java) { copy.copy(source, dest) }
        assertEquals("original", source.readText())
        assertEquals("foreign", File(second, "sentinel").readText())
        assertFalse(File(dest, source.name).exists())
    }

    @Test fun swappedWorkspaceKeepingTheCompletedOutputCannotPublishIt() {
        val copy = client(progress = {
            if (it.files == 1L) {
                val work = workspace()
                replaceDirectory(work, File(work, "output"))
            }
        })
        assertThrows(IOException::class.java) { copy.copy(source, dest) }
        assertEquals("original", source.readText())
        assertEquals("foreign", File(workspace(), "sentinel").readText())
        assertEquals("original", File(workspace(), "output").readText())
        assertFalse(File(dest, source.name).exists())
    }

    @Test fun replacementAfterPublishKeepingDestinationBytesCannotRetireOriginal() {
        val target = File(dest, source.name)
        var swapped = false
        val moving = client(cancelled = {
            if (!swapped && target.isFile) {
                swapped = true
                replaceDirectory(dest, target)
            }
            false
        })
        val error = assertThrows(PublishedMoveException::class.java) { moving.move(source, dest) }
        assertTrue(swapped)
        assertEquals(target, error.destination)
        assertEquals("original", source.readText())
        assertEquals("original", target.readText())
        assertEquals("foreign", File(dest, "sentinel").readText())
        assertTrue(client().listTrash().isEmpty())
    }

    @Test fun laterRenameWithTheSameFileInANewParentRollsBackEarlierRename() {
        val parent = Files.createDirectory(first.toPath().resolve("later")).toFile()
        val later = File(parent, "other").apply { writeText("later") }
        val renaming = client(progress = {
            if (it.files == 1L) replaceDirectory(parent, later)
        })
        assertThrows(IOException::class.java) {
            renaming.batchRename(linkedMapOf(source to "renamed", later to "also-renamed"))
        }
        assertEquals("original", source.readText())
        assertEquals("later", later.readText())
        assertEquals("foreign", File(parent, "sentinel").readText())
        assertFalse(File(first, "renamed").exists())
        assertFalse(File(parent, "also-renamed").exists())
    }

    @Test fun sameVolumeMoveCannotPublishIntoAReplacedFolder() {
        val parent = Files.createDirectory(first.toPath().resolve("target")).toFile()
        var checks = 0
        val moving = client(cancelled = {
            if (++checks == 2) replaceDirectory(parent)
            false
        })
        assertThrows(IOException::class.java) { moving.move(source, parent) }
        assertEquals("original", source.readText())
        assertEquals("foreign", File(parent, "sentinel").readText())
        assertFalse(File(parent, source.name).exists())
    }

    @Test fun preflightCannotRetargetZipToADifferentDirectory() {
        var checks = 0
        val packing = client(cancelled = {
            if (++checks == 2) replaceDirectory(dest)
            false
        })
        assertThrows(IOException::class.java) { packing.zip(listOf(source), dest, "result") }
        assertEquals("original", source.readText())
        assertEquals("foreign", File(dest, "sentinel").readText())
        assertFalse(File(dest, "result.zip").exists())
    }
}
