package com.wangfind.android.ops

import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * A disposable JVM is stopped at known file-operation boundaries. This is a hard process
 * exit with no finally blocks. It does not simulate loss of device power or Android Doze.
 */
class InterruptedOperationTest {
    @get:Rule val temp = TemporaryFolder()
    private val root get() = temp.root.canonicalFile
    private val first by lazy { temp.newFolder("first").canonicalFile }
    private val second by lazy { temp.newFolder("second").canonicalFile }
    private val privateDir by lazy { temp.newFolder("private").canonicalFile }
    private val bytes = ByteArray(384 * 1024 + 7) { (it * 31).toByte() }
    private val original by lazy { File(first, "report.bin").apply { writeBytes(bytes) } }
    private val target get() = File(second, "report.bin")
    private fun reopened() = FileOps(listOf(first, second), privateDir)

    private fun interruptAt(stage: String) {
        assertTrue(original.isFile && second.isDirectory && privateDir.isDirectory)
        temp.newFile("synthetic-test-only")
        val executable = File(System.getProperty("java.home"), "bin/java")
        val classpath = listOf(
            StopAtFileBoundary::class.java, FileOps::class.java, Unit::class.java
        ).map { type ->
            val location = requireNotNull(type.protectionDomain?.codeSource?.location)
            File(location.toURI()).path
        }
            .distinct().joinToString(File.pathSeparator)
        val child = ProcessBuilder(
            executable.path, "-Xmx96m", "-cp", classpath,
            StopAtFileBoundary::class.java.name, root.path, stage
        ).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        val worker = Executors.newSingleThreadExecutor()
        try {
            val line = worker.submit<String> { child.inputStream.bufferedReader().readLine() }
            assertEquals("reached-" + stage, line.get(30, TimeUnit.SECONDS))
            assertTrue(child.isAlive)
            child.destroyForcibly()
            assertTrue(child.waitFor(10, TimeUnit.SECONDS))
            assertNotEquals(0, child.exitValue())
        } finally {
            if (child.isAlive) {
                child.destroyForcibly()
                check(child.waitFor(10, TimeUnit.SECONDS))
            }
            child.inputStream.close()
            child.outputStream.close()
            worker.shutdownNow()
        }
    }

    @Test fun stoppedInsideDestinationWriteLeavesOriginalAndHiddenPartialOnly() {
        interruptAt("writing")
        val ops = reopened()
        assertArrayEquals(bytes, original.readBytes())
        assertFalse(target.exists())
        val work = second.listFiles()!!.single { it.name.startsWith(WORK) }
        val partial = File(work, "output")
        assertTrue(partial.length() in 1L until bytes.size.toLong())
        assertThrows(IOException::class.java) { ops.checked(partial) }
        assertTrue(ops.listTrash().isEmpty())
        assertArrayEquals(bytes, ops.move(original, second).readBytes())
        assertTrue(partial.isFile)
        assertArrayEquals(bytes, ops.restore(ops.listTrash().single().id).readBytes())
    }

    @Test fun stoppedAfterDestinationPublishLeavesTwoCompleteFilesAndRetryConflicts() {
        interruptAt("published")
        val ops = reopened()
        assertArrayEquals(bytes, original.readBytes())
        assertArrayEquals(bytes, target.readBytes())
        assertTrue(ops.listTrash().isEmpty())
        assertThrows(FileAlreadyExistsException::class.java) { ops.move(original, second) }
        assertArrayEquals(bytes, original.readBytes())
        assertArrayEquals(bytes, target.readBytes())
    }

    @Test fun stoppedAfterReceiptPreparationCannotCreateAPhantomDeletion() {
        interruptAt("prepared")
        val ops = reopened()
        assertArrayEquals(bytes, original.readBytes())
        val slot = File(first, TRASH).listFiles()!!.single()
        assertTrue(File(slot, "origin.txt").isFile)
        assertTrue(File(privateDir, slot.name + ".txt").isFile)
        assertFalse(File(slot, "data").exists())
        assertTrue(ops.listTrash().isEmpty())
        assertThrows(IOException::class.java) { ops.purge(slot.name) }
        assertThrows(IOException::class.java) { ops.restore(slot.name) }
        assertArrayEquals(bytes, original.readBytes())
    }

    @Test fun stoppedAfterRetiringSourceCanRecoverFromDiskWithoutAnyQueueState() {
        interruptAt("retired")
        assertFalse(original.exists())
        assertArrayEquals(bytes, target.readBytes())
        val ops = reopened()
        val row = ops.listTrash().single()
        assertEquals(original, row.original)
        assertEquals(bytes.size.toLong(), row.size)
        assertFalse(row.metadataMissing)
        assertArrayEquals(bytes, ops.restore(row.id).readBytes())
        assertArrayEquals(bytes, target.readBytes())
        assertTrue(reopened().listTrash().isEmpty())
    }

    @Test fun stoppedAfterFirstZipEntryLeavesNoPublishedFolderAndCanRetry() {
        val archive = File(first, "fixture.zip")
        ZipOutputStream(archive.outputStream()).use { zip ->
            for (name in listOf("first.bin", "second.bin")) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        val expected = archive.readBytes()
        interruptAt("extracting")
        assertFalse(File(second, "expanded").exists())
        assertArrayEquals(expected, archive.readBytes())
        val stage = second.listFiles()!!.single { it.name.startsWith(WORK) }
        assertArrayEquals(bytes, File(stage, "output/first.bin").readBytes())
        assertFalse(File(stage, "output/second.bin").exists())
        val retry = reopened().unzip(archive, second, "expanded")
        assertArrayEquals(bytes, File(retry, "first.bin").readBytes())
        assertArrayEquals(bytes, File(retry, "second.bin").readBytes())
        assertArrayEquals(expected, archive.readBytes())
    }
}

/** Only the child launched with this test fixture blocks. The parent always owns its Process. */
internal object StopAtFileBoundary {
    @JvmStatic fun main(arguments: Array<String>) {
        require(arguments.size == 2)
        val base = File(arguments[0]).canonicalFile
        require(File(base, "synthetic-test-only").isFile)
        val first = File(base, "first")
        val second = File(base, "second")
        val privateDir = File(base, "private")
        require(listOf(first, second, privateDir).all { it.isDirectory && it == it.canonicalFile })
        val stage = arguments[1]
        val source = File(first, "report.bin")
        val target = File(second, source.name)
        fun stopPoint(): Nothing {
            println("reached-" + stage)
            System.out.flush()
            System.`in`.read()
            error("child resumed unexpectedly")
        }
        val ops = FileOps(listOf(first, second), privateDir, progress = { p ->
            if (stage == "writing" && p.bytes > 0 && p.files == 0L) stopPoint()
            if (stage == "extracting" && p.files == 1L) stopPoint()
        }, cancelled = {
            if (stage == "published" && source.isFile && target.isFile) stopPoint()
            if (stage == "prepared") {
                val slot = File(first, TRASH).listFiles()?.singleOrNull()
                if (slot != null && File(slot, "origin.txt").isFile && !File(slot, "data").exists()) stopPoint()
            }
            false
        })
        when (stage) {
            "prepared" -> ops.trash(source)
            "extracting" -> ops.unzip(File(first, "fixture.zip"), second, "expanded")
            "writing", "published", "retired" -> ops.move(source, second)
            else -> error("unknown boundary")
        }
        if (stage == "retired") stopPoint()
        error("requested boundary was not reached")
    }
}
