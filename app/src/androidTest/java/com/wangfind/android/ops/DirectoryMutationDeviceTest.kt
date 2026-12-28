package com.wangfind.android.ops

import android.os.Build
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Private, synthetic trees only. No shared storage, media scanner or broad access grant. */
@RunWith(AndroidJUnit4::class)
class DirectoryMutationDeviceTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val cache = runner.targetContext.cacheDir.toPath().toRealPath()
    private val suite = Files.createTempDirectory(cache, "wf-directory-")
    private val suiteKey = key(suite)
    private val root = Files.createDirectory(suite.resolve("volume"))
    private val left = Files.createDirectory(root.resolve("left"))
    private val right = Files.createDirectory(root.resolve("right"))
    private val receipts = Files.createDirectory(suite.resolve("receipts")).toFile()
    private val data = ByteArray(4097) { (it % 251).toByte() }
    private fun client() = FileOps(listOf(root.toFile()), receipts)

    private fun key(path: Path) = requireNotNull(
        Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS).fileKey()
    )

    private fun sample(): Path {
        val folder = Files.createDirectory(left.resolve("资料"))
        Files.createDirectory(folder.resolve("空目录"))
        val nested = Files.createDirectory(folder.resolve("附件"))
        Files.write(nested.resolve("样本.bin"), data)
        return folder
    }

    private fun checkTree(folder: Path) {
        assertEquals(setOf("空目录", "附件"), folder.toFile().list()!!.toSet())
        assertTrue(Files.isDirectory(folder.resolve("空目录"), NOFOLLOW_LINKS))
        assertTrue(folder.resolve("空目录").toFile().list()!!.isEmpty())
        assertArrayEquals(data, Files.readAllBytes(folder.resolve("附件/样本.bin")))
    }

    private fun report(outcome: String) {
        runner.sendStatus(2, Bundle().apply {
            putString("stream", "WF_DIRECTORY_MUTATION api=${Build.VERSION.SDK_INT} $outcome\n")
        })
    }

    @Test fun nonEmptyDirectoryMovesAndRestoresWithoutReplacingANewerFolder() {
        val source = sample()
        val initialKey = key(source)
        val renamed = client().move(source.toFile(), left.toFile(), "归档").toPath()
        assertTrue(Files.notExists(source, NOFOLLOW_LINKS))
        assertEquals(initialKey, key(renamed))
        checkTree(renamed)

        val moved = client().move(renamed.toFile(), right.toFile()).toPath()
        assertEquals(right.resolve("归档"), moved)
        assertTrue(Files.notExists(renamed, NOFOLLOW_LINKS))
        checkTree(moved)
        val backups = client().listTrash()
        if (backups.isEmpty()) {
            assertEquals(initialKey, key(moved))
        } else {
            // A provider without unix:dev uses a verified copy with a recoverable original.
            val backup = backups.single()
            assertEquals(renamed.toFile(), backup.original)
            assertEquals(renamed.toFile(), client().restore(backup.id))
            assertEquals(initialKey, key(renamed))
            checkTree(renamed)
        }

        val movedKey = key(moved)
        val row = client().trash(moved.toFile())
        assertTrue(row.directory)
        assertEquals(data.size.toLong(), row.size)
        assertTrue(Files.notExists(moved, NOFOLLOW_LINKS))
        val newer = Files.createDirectory(moved)
        val marker = Files.write(newer.resolve("后来.txt"), byteArrayOf(7))
        assertThrows(FileAlreadyExistsException::class.java) { client().restore(row.id) }
        val restored = client().restore(row.id, "恢复").toPath()
        assertEquals(right.resolve("恢复"), restored)
        assertEquals(movedKey, key(restored))
        checkTree(restored)
        assertArrayEquals(byteArrayOf(7), Files.readAllBytes(marker))
        assertTrue(client().listTrash().isEmpty())
        report("move=1 sibling_backups=${backups.size} restore_conflict=1 restore_as=1")
    }

    @Test fun aDanglingLinkIsAnOccupiedDestination() {
        val source = sample()
        val missing = suite.resolve("missing")
        val link = Files.createSymbolicLink(right.resolve(source.fileName), missing)
        assertThrows(FileAlreadyExistsException::class.java) {
            client().move(source.toFile(), right.toFile())
        }
        assertTrue(Files.isSymbolicLink(link))
        assertEquals(missing, Files.readSymbolicLink(link))
        assertTrue(Files.notExists(missing, NOFOLLOW_LINKS))
        checkTree(source)
        assertTrue(client().listTrash().isEmpty())
        report("dangling_conflict=1 source_preserved=1")
    }

    @Test fun aNestedLinkCannotBringAnUnselectedTreeIntoAnOperation() {
        val source = sample()
        val outside = Files.createDirectory(suite.resolve("sentinel"))
        val marker = Files.write(outside.resolve("keep.bin"), byteArrayOf(5))
        val link = Files.createSymbolicLink(source.resolve("附件/alias"), outside)
        assertThrows(IOException::class.java) { client().size(source.toFile()) }
        assertThrows(IOException::class.java) { client().copy(source.toFile(), right.toFile()) }
        assertThrows(IOException::class.java) { client().trash(source.toFile()) }
        assertTrue(Files.isSymbolicLink(link))
        assertEquals(outside, Files.readSymbolicLink(link))
        assertArrayEquals(byteArrayOf(5), Files.readAllBytes(marker))
        checkTree(source)
        assertTrue(right.toFile().list()!!.isEmpty())
        assertTrue(client().listTrash().isEmpty())
        report("nested_link_denied=3 sentinel_preserved=1")
    }

    @After fun cleanup() {
        check(suite.parent == cache && key(suite) == suiteKey)
        // The default traversal visits each link itself, never its target.
        Files.walkFileTree(suite, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.delete(file)
                return FileVisitResult.CONTINUE
            }
            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.delete(dir)
                return FileVisitResult.CONTINUE
            }
        })
        assertTrue(Files.notExists(suite, NOFOLLOW_LINKS))
        report("cleanup=1")
    }
}
