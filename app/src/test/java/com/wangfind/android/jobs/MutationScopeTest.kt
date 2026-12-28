package com.wangfind.android.jobs

import com.wangfind.android.model.Entry
import com.wangfind.android.model.Op
import com.wangfind.android.storage.StaleEntry
import com.wangfind.android.storage.Volume
import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MutationScopeTest {
    @get:Rule val workspace = TemporaryFolder()

    @Test fun queuedDeleteAndCopyRetainImmutableSelection() {
        val original = Entry("/v/A.pdf", "A.pdf", identity = "11:2")
        val replacement = Entry("/v/C.pdf", "C.pdf", identity = "21:2")
        for (op in listOf(Op.TRASH, Op.CUT, Op.COPY, Op.PURGE)) {
            val supplied = mutableListOf(original, replacement)
            val frozen = Command.Files(op, supplied).freezeSelection() as Command.Files
            supplied.clear()
            assertEquals(listOf(original, replacement), frozen.entries)
            assertNotSame(supplied, frozen.entries)
        }
    }

    @Test fun conflictCannotBeResumedOnAReplacementCardAtTheSamePath() {
        val root = workspace.newFolder("volume")
        val volume = Volume(root, "存储", "external")
        val path = File(root, "目标").apply { mkdir() }
        val scope = MutationScope.capture(Command.Create(path, "同名", false), listOf(volume))
        scope.verify(listOf(volume))
        assertThrows(StaleEntry::class.java) { scope.verify(listOf(volume.copy(mediaName = "other"))) }
        Files.move(root.toPath(), File(workspace.root, "detached").toPath())
        assertTrue(path.mkdirs())
        assertThrows(StaleEntry::class.java) { scope.verify(listOf(volume)) }
        assertTrue(path.listFiles()!!.isEmpty())
    }

    @Test fun contentsMayChangeButReplacingTheDestinationDirectoryInvalidatesAProposal() {
        val root = workspace.newFolder("volume")
        val roots = listOf(Volume(root, "存储", "test"))
        val folder = File(root, "目标").apply { mkdir() }
        val source = File(root, "a").apply { writeText("safe") }
        val command = Command.Files(Op.CUT, listOf(Entry(source.path, source.name)), destination = folder)
        val scope = MutationScope.capture(command, roots)
        File(folder, "other").writeText("new data")
        scope.verify(roots)
        scope.verifyTarget(folder, roots)
        Files.move(folder.toPath(), File(root, "original").toPath())
        assertTrue(folder.mkdir())
        assertThrows(StaleEntry::class.java) { scope.verifyTarget(folder, roots) }
        assertThrows(StaleEntry::class.java) { scope.verify(roots) }
        assertEquals("safe", source.readText())
    }

    @Test fun restoredEntryIsBoundToTheOriginalParentAndVolume() {
        val root = workspace.newFolder("card")
        val roots = listOf(Volume(root, "存储", "test"))
        val parent = File(root, "Downloads").apply { mkdir() }
        val entry = Entry("receipt-id", "test.pdf", evidence = File(parent, "test.pdf").path)
        val scope = MutationScope.capture(Command.Files(Op.RESTORE, listOf(entry)), roots)
        Files.move(parent.toPath(), File(root, "detached").toPath())
        assertTrue(parent.mkdir())
        assertThrows(StaleEntry::class.java) { scope.verify(roots) }
    }
}
