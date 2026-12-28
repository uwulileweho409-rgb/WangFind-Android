package com.wangfind.android.jobs

import com.wangfind.android.WangFind
import com.wangfind.android.model.Op
import com.wangfind.android.ops.stat
import com.wangfind.android.storage.Volumes
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The original remains live under a different name, so the filesystem cannot reuse its
 * inode in these fixtures. Bytes and mtime alone cannot distinguish the replacement.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = WangFind::class)
class OperationSourceIdentityTest : QueueGrantFixture() {
    private fun unkeyed(file: File) = entry(file).copy(identity = "")

    private fun replace(file: File): File {
        val stamp = file.toPath().stat()
        val saved = Files.move(file.toPath(), file.toPath().resolveSibling(file.name + "-saved")).toFile()
        if (stamp.isDirectory) {
            assertTrue(file.mkdir())
            File(file, "child").writeText("new")
        } else {
            file.writeText("x".repeat(stamp.size().toInt()))
        }
        Files.setLastModifiedTime(file.toPath(), stamp.lastModifiedTime())
        val current = file.toPath().stat()
        assertNotNull(stamp.fileKey())
        assertNotEquals(stamp.fileKey(), current.fileKey())
        assertEquals(stamp.lastModifiedTime(), current.lastModifiedTime())
        if (stamp.isRegularFile) assertEquals(stamp.size(), current.size())
        return saved
    }

    @Test fun anEmptyEntryIdentityDoesNotAuthorizeMovingASameLengthReplacement() = runBlocking {
        val source = original("one")
        val existing = File(card, "one").apply { writeText("existing") }
        assertTrue(queue.submit(Command.Files(Op.CUT, listOf(unkeyed(source)), destination = card)))
        prompt(source.name)
        val saved = replace(source)
        queue.resolve(queue.collision.value, "chosen")
        barrier()
        assertEquals("source-one", saved.readText())
        assertEquals("x".repeat(saved.length().toInt()), source.readText())
        assertEquals("existing", existing.readText())
        assertFalse(File(card, "chosen").exists())
        assertFalse(File(primary, ".wangfind-trash").exists())
    }

    @Test fun aReplacedFolderCannotBeCopiedUnderThePreviouslyConfirmedName() = runBlocking {
        val folder = Files.createDirectory(primary.toPath().resolve("original")).toFile()
        File(folder, "child").writeText("old")
        val existing = File(card, folder.name).apply { writeText("existing") }
        assertTrue(queue.submit(Command.Files(Op.COPY, listOf(unkeyed(folder)), destination = card)))
        prompt(folder.name)
        val saved = replace(folder)
        queue.resolve(queue.collision.value, "chosen")
        barrier()
        assertEquals("old", File(saved, "child").readText())
        assertEquals("new", File(folder, "child").readText())
        assertEquals("existing", existing.readText())
        assertFalse(File(card, "chosen").exists())
    }

    @Test fun theSecondMoveRechecksItsOwnIdentityAndLeavesTheFirstCommitted() = runBlocking {
        val first = original("done")
        val waiting = original("waiting")
        val initial = File(card, waiting.name).apply { writeText("prior") }
        val request = Command.Files(Op.CUT, listOf(unkeyed(first), unkeyed(waiting)), destination = card)
        assertTrue(queue.submit(request))
        prompt(waiting.name)
        assertFalse(first.exists())
        val saved = replace(waiting)
        queue.resolve(queue.collision.value, "chosen")
        barrier()
        assertEquals("source-done", File(card, first.name).readText())
        assertEquals("source-waiting", saved.readText())
        assertTrue(waiting.isFile)
        assertEquals("prior", initial.readText())
        assertFalse(File(card, "chosen").exists())
    }

    @Test fun completedAndSkippedItemsAreNeverReevaluatedWhenTheThirdItemResumes() = runBlocking {
        val a = original("a")
        val b = original("b")
        val c = original("c")
        val existingB = File(card, b.name).apply { writeText("prior-b") }
        val existingC = File(card, c.name).apply { writeText("prior-c") }
        val request = Command.Files(Op.COPY, listOf(unkeyed(a), unkeyed(b), unkeyed(c)), destination = card)
        assertTrue(queue.submit(request))
        assertTrue(prompt(b.name).canSkip)
        val savedA = replace(a)
        queue.resolve(queue.collision.value, "")
        assertTrue(prompt(c.name).canRename)
        val savedB = replace(b)
        queue.resolve(queue.collision.value, "chosen")
        barrier()
        assertEquals("source-a", File(card, "a").readText())
        assertEquals("source-c", File(card, "chosen").readText())
        assertEquals("prior-b", existingB.readText())
        assertEquals("prior-c", existingC.readText())
        assertEquals("source-a", savedA.readText())
        assertEquals("source-b", savedB.readText())
        assertTrue(a.isFile && b.isFile && c.isFile)
    }

    @Test fun theSourceProofForATrashCommandCannotBeReboundToALaterOccupant() = runBlocking {
        val source = original("picked")
        val command = Command.Files(Op.TRASH, listOf(unkeyed(source)))
        val guard = MutationScope.capture(command, Volumes.list(app))
        val saved = replace(source)
        assertTrue(queue.submit(command.copy(destinationScope = guard)))
        barrier()
        assertTrue(source.isFile)
        assertEquals("source-picked", saved.readText())
        assertFalse(File(primary, ".wangfind-trash").exists())
    }

    @Test fun aRenamePromptCannotRetargetAnUnkeyedEntry() = runBlocking {
        val source = original("before")
        val conflict = original("name")
        assertTrue(queue.submit(Command.Files(Op.RENAME, listOf(unkeyed(source)), conflict.name)))
        prompt(conflict.name)
        val saved = replace(source)
        queue.resolve(queue.collision.value, "after")
        barrier()
        assertTrue(source.isFile)
        assertEquals("source-before", saved.readText())
        assertEquals("source-name", conflict.readText())
        assertFalse(File(primary, "after").exists())
    }

    @Test fun zipCannotPackAChangedSelectionAfterANameConflict() = runBlocking {
        val a = original("a")
        val b = original("b")
        val previous = original("bundle.zip")
        assertTrue(queue.submit(Command.Files(Op.ZIP, listOf(unkeyed(a), unkeyed(b)), previous.name)))
        prompt(previous.name)
        val saved = replace(b)
        queue.resolve(queue.collision.value, "alternate.zip")
        barrier()
        assertEquals("source-a", a.readText())
        assertEquals("source-b", saved.readText())
        assertTrue(b.isFile)
        assertEquals("source-bundle.zip", previous.readText())
        assertFalse(File(primary, "alternate.zip").exists())
    }
}
