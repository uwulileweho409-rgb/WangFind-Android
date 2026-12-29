package com.wangfind.android.jobs

import com.wangfind.android.model.Entry
import com.wangfind.android.model.Op
import com.wangfind.android.storage.Volume
import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StaleSourceParentsTest {
    @get:Rule val temp = TemporaryFolder()
    private val root by lazy { temp.newFolder("volume").canonicalFile }
    private val volumes by lazy { listOf(Volume(root, "测试", "external_primary")) }
    private fun entry(file: File) = Entry(file.path, file.name, root = root.path)
    private fun folder(name: String) = File(root, name).apply { check(mkdirs()) }

    @Test fun refreshesDistinctRemainingSourceParentsOnlyIncludingMissingFilesAndVolumeRoot() {
        val done = folder("done")
        val inbox = folder("Download")
        val target = folder("target")
        val current = File(inbox, "same.pdf").apply { writeText("replacement") }
        val command = Command.Files(Op.CUT, listOf(
            entry(File(done, "done.pdf")), entry(current).copy(identity = "old"),
            entry(File(inbox, "gone.pdf")), entry(File(root, "missing.pdf"))
        ), destination = target)
        assertEquals(setOf(inbox, root), staleSourceParents(command, 1, volumes))
        assertEquals("replacement", current.readText())
        assertEquals("old", command.entries[1].identity)
        assertTrue(staleSourceParents(command, 4, volumes).isEmpty())
        assertTrue(staleSourceParents(command, 0, emptyList()).isEmpty())
        assertTrue(staleSourceParents(Command.Create(inbox, "new", false), 0, volumes).isEmpty())
    }

    @Test fun virtualIdsProtectedPathsAndSymlinksCannotRequestReconciliation() {
        val real = File(root, "file").apply { writeText("source") }
        val entries = listOf(entry(real), Entry("receipt", "receipt", evidence = real.path))
        for (op in listOf(Op.RESTORE, Op.PURGE)) {
            assertTrue(staleSourceParents(Command.Files(op, entries), 0, volumes).isEmpty())
        }
        val outside = temp.newFolder("elsewhere")
        val link = Files.createSymbolicLink(File(root, "link").toPath(), outside.toPath()).toFile()
        val restricted = listOf("Android/data", "Android/obb", "Android/sandbox",
            ".wangfind-trash", ".wangfind-work-temp").map(::folder)
        val invalid = listOf(
            entry(File(outside, "f")), entry(link), entry(File(link, "f")),
            entry(real).copy(root = outside.path), entry(File(root, "../f")),
            entry(File(root, ".")), Entry("receipt", "receipt")
        ) + restricted.flatMap { listOf(entry(it), entry(File(it, "f"))) }
        assertTrue(staleSourceParents(Command.Files(Op.TRASH, invalid), 0, volumes).isEmpty())
    }

    @Test fun limitsBothCandidateCountAndDistinctParents() {
        val choices = List(40) { i -> entry(File(folder("dir$i"), "missing")) }
        assertEquals(choices.take(8).map { File(it.path).parentFile }.toSet(),
            staleSourceParents(Command.Files(Op.COPY, choices), 0, volumes))
        val invalid = List(32) { Entry("virtual", "f") }
        assertTrue(staleSourceParents(Command.Files(Op.COPY, invalid + choices), 0, volumes).isEmpty())
    }
}
