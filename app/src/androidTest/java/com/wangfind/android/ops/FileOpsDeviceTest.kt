package com.wangfind.android.ops

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.CancellationException
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** No permission requests or shared user files. These are fresh private cache subdirectories. */
@RunWith(AndroidJUnit4::class)
class FileOpsDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val scratch = mutableListOf<File>()

    private fun sandbox(parent: File): File =
        Files.createTempDirectory(parent.toPath(), "wf-test-").toRealPath().toFile().also { scratch.add(it) }

    @After fun cleanup() {
        scratch.forEach { root ->
            Files.walkFileTree(root.toPath(), object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.delete(file)
                    return FileVisitResult.CONTINUE
                }
                override fun postVisitDirectory(dir: Path, exc: java.io.IOException?): FileVisitResult {
                    if (exc != null) throw exc
                    Files.delete(dir)
                    return FileVisitResult.CONTINUE
                }
            })
        }
    }

    @Test fun androidSharedStorageRoundTripAndReopen() {
        val local = sandbox(context.cacheDir)
        val external = sandbox(requireNotNull(context.externalCacheDir))
        val recovery = sandbox(context.cacheDir)
        val roots = listOf(local, external)
        val ops = FileOps(roots, recovery)
        val payload = ByteArray(280_013) { (it % 251).toByte() }
        val original = ops.importStream(payload.inputStream(), local, "毕业设计.pdf")
        val dest = ops.move(original, external)
        assertFalse(original.exists())
        assertArrayEquals(payload, dest.readBytes())
        val archive = ops.zip(listOf(dest), external, "文件.zip")
        val restoredFolder = ops.unzip(archive, external)
        assertArrayEquals(payload, File(restoredFolder, dest.name).readBytes())
        val removed = ops.trash(dest)
        val reopened = FileOps(roots, recovery)
        assertEquals(2, reopened.listTrash().size)
        assertArrayEquals(payload, reopened.restore(removed.id).readBytes())
        val backup = reopened.listTrash().single()
        assertEquals(original, backup.original)
        reopened.purge(backup.id)
        assertTrue(reopened.listTrash().isEmpty())
        assertArrayEquals(payload, dest.readBytes())
    }

    @Test fun androidMoveAcrossSiblingFoldersDoesNotDependOnFileStoreAccess() {
        val root = sandbox(requireNotNull(context.externalCacheDir))
        val ops = FileOps(listOf(root), sandbox(context.cacheDir))
        val left = ops.create(root, "左侧", true)
        val right = ops.create(root, "右侧", true)
        val source = ops.importStream("test".byteInputStream(), left, "样本.txt")
        val moved = ops.move(source, right)
        assertFalse(source.exists())
        assertEquals(File(right, source.name), moved)
        assertEquals("test", moved.readText())
    }

    @Test fun androidCancellationLeavesNoVisiblePartialContent() {
        val target = sandbox(requireNotNull(context.externalCacheDir))
        var stop = false
        val ops = FileOps(listOf(target), sandbox(context.cacheDir), { stop = it.bytes > 0 }, { stop })
        assertThrows(CancellationException::class.java) {
            ops.importStream(ByteArray(524_288).inputStream(), target, "中断.pdf")
        }
        assertTrue(target.listFiles()!!.isEmpty())
    }
}
