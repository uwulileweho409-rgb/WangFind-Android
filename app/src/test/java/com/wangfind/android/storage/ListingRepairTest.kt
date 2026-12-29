package com.wangfind.android.storage

import com.wangfind.android.model.Entry
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ListingRepairTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun removedTreeRechecksOnlyItsSurvivingParentAndPreservesReplacement() = runBlocking<Unit> {
        val volume = Volume(temp.newFolder("storage").canonicalFile, "测试", "test")
        val folder = File(volume.dir, "QuarkArchive").apply { mkdir() }
        val replacement = File(folder, "replaced").apply { writeText("other") }
        val missing = File(folder, "missing.pdf")
        val child = File(folder, "removed/child.txt")
        val rows = listOf(replacement, missing, child).map { Entry(it.path, it.name, root = volume.root) }
        assertEquals(setOf(folder), staleParents(rows, listOf(volume)) { true })
        assertTrue(staleParents(rows.take(1), listOf(volume)) { true }.isEmpty())
        assertEquals("other", replacement.readText())
        assertTrue(staleParents(rows, emptyList()) { true }.isEmpty())
        assertTrue(staleParents(rows, listOf(volume)) { false }.isEmpty())
    }

    @Test fun aNewObjectAtTheSamePathRequestsParentRepairWithoutRemovingItsBytes() = runBlocking<Unit> {
        val root = temp.newFolder("replace").canonicalFile
        val volume = Volume(root, "测试", "test")
        val file = File(root, "name.txt").apply { writeText("before") }
        val entry = Entry(file.path, file.name, size = file.length(), modified = file.lastModified(), root = root.path)
        file.writeText("longer replacement")
        check(file.setLastModified(entry.modified))
        assertEquals(setOf(root), staleParents(listOf(entry), listOf(volume)) { true })
        assertEquals("longer replacement", file.readText())
        assertTrue(staleParents(listOf(entry), listOf(volume)) { false }.isEmpty())
    }

    @Test fun sizeChangeWithUnknownTimestampRechecksOnlyTheReadableParent() = runBlocking<Unit> {
        val root = temp.newFolder("unknownTime").canonicalFile
        val volume = Volume(root, "测试", "test")
        val folder = File(root, "downloads").apply { assertTrue(mkdir()) }
        val file = File(folder, "notes.txt").apply { writeText("old") }
        val entry = Entry(file.path, file.name, size = file.length(), modified = 0L, root = volume.root)
        assertTrue(staleParents(listOf(entry), listOf(volume)) { true }.isEmpty())
        file.appendText(" data")
        assertEquals(setOf(folder), staleParents(listOf(entry), listOf(volume)) { true })
        assertTrue(staleParents(listOf(entry), listOf(volume)) { false }.isEmpty())
        assertEquals("old data", file.readText())

        val empty = File(folder, "empty.txt").apply { assertTrue(createNewFile()) }
        val indexed = Entry(empty.path, empty.name, id = 1L, root = volume.root)
        assertTrue(staleParents(listOf(indexed), listOf(volume)) { true }.isEmpty())
        empty.writeText("filled")
        assertEquals(setOf(folder), staleParents(listOf(indexed), listOf(volume)) { true })
    }

    @Test fun aDirectoryReplacedByAFileRechecksItsParentForIndexedDescendants() = runBlocking<Unit> {
        val root = temp.newFolder("ancestor").canonicalFile
        val volume = Volume(root, "测试", "test")
        val folder = File(root, "downloads").apply { assertTrue(mkdir()) }
        val oldDir = File(folder, "bundle").apply { assertTrue(mkdir()) }
        val child = File(oldDir, "paper.pdf").apply { writeText("original") }
        val rows = listOf(Entry(child.path, child.name, root = volume.root))
        val moved = File(folder, "archive")
        Files.move(oldDir.toPath(), moved.toPath())
        oldDir.writeText("replacement")
        assertEquals(setOf(folder), staleParents(rows, listOf(volume)) { true })
        assertTrue(staleParents(rows, listOf(volume)) { false }.isEmpty())
        assertEquals("replacement", oldDir.readText())
        assertEquals("original", File(moved, child.name).readText())
    }

    @Test fun privateFoldersAndSymlinksAreNeverFollowed() = runBlocking<Unit> {
        val root = temp.newFolder("root").canonicalFile
        val volume = Volume(root, "测试", "test")
        Files.createSymbolicLink(File(root, "alias").toPath(), temp.newFolder("other").toPath())
        Files.createSymbolicLink(File(root, "fileAlias").toPath(), temp.newFile("outside.txt").toPath())
        File(root, "Android").mkdir()
        val rows = listOf("alias/a", "fileAlias/a", ".wangfind-trash/uuid/data", "Android/data/app/file", "../outside").map {
            Entry(File(root, it).path, it, root = root.path)
        }
        assertTrue(staleParents(rows, listOf(volume)) { true }.isEmpty())
    }
}
