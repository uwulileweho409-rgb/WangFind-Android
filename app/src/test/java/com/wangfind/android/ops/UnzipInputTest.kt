package com.wangfind.android.ops

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UnzipInputTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun changedFirstMemberWithOriginalLengthTimeAndIdentity() = run(false)
    @Test fun anotherArchiveDuringTheStagedOutputDigest() = run(true)

    @Test fun aNewChildDuringInputVerificationCannotBePublishedOrRemoved() {
        val volume = temp.newFolder("volume").canonicalFile
        val fs = SafeFiles(listOf(volume), temp.newFolder("receipts"))
        val destination = volume.toPath().resolve("extracted")
        val task = OpTask({}, { false })
        lateinit var newFile: File
        var checked = false
        var published = false
        assertThrows(IOException::class.java) {
            fs.stage(destination, task, afterPublish = { published = true }, verifyInput = {
                checked = true
                val parent = requireNotNull(newFile.parentFile).toPath()
                val stamp = Files.getLastModifiedTime(parent)
                newFile.writeText("created separately")
                Files.setLastModifiedTime(parent, stamp)
            }) { tree ->
                tree.directory(tree.root)
                val nested = tree.root.resolve("nested")
                tree.directory(nested)
                tree.write(nested.resolve("first.txt")) { it.write("original".toByteArray()) }
                newFile = nested.resolve("another.txt").toFile()
            }
        }
        assertTrue(checked)
        assertFalse(published)
        assertFalse(destination.toFile().exists())
        assertEquals("created separately", newFile.readText())
    }

    private fun run(replaced: Boolean) {
        val root = temp.newFolder("volume").canonicalFile
        val receipts = temp.newFolder("receipts").canonicalFile
        val inputs = File(root, "downloads").apply { assertTrue(mkdir()) }
        val archive = File(inputs, "sample.zip")
        val previous = File(inputs, "original.zip")
        val destination = File(root, "output").apply { assertTrue(mkdir()) }
        val published = File(destination, "result")
        fun content(first: String) = ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { stream ->
                for ((name, block) in listOf("first.txt" to first, "last.txt" to "unchanged")) {
                    val data = block.toByteArray()
                    stream.putNextEntry(ZipEntry(name).apply {
                        time = 1_704_067_200_000L
                        method = ZipEntry.STORED
                        size = data.size.toLong()
                        crc = CRC32().apply { update(data) }.value
                    })
                    stream.write(data)
                    stream.closeEntry()
                }
            }
        }.toByteArray()
        val older = content("old")
        val newer = content("new")
        assertEquals(older.size, newer.size)
        archive.writeBytes(older)
        val before = archive.toPath().stat()
        var written = 0L
        var checks = 0
        var changed = false
        val notified = mutableListOf<File>()
        fun revise() {
            assertFalse(changed)
            changed = true
            if (replaced) Files.move(archive.toPath(), previous.toPath())
            archive.writeBytes(newer)
            Files.setLastModifiedTime(archive.toPath(), before.lastModifiedTime())
            assertEquals(!replaced, before.matches(archive.toPath().stat()))
            assertFalse(published.exists())
        }
        val client = FileOps(listOf(root), receipts, progress = {
            written = it.files
            if (!replaced && !changed && written == 1L) revise()
        }, cancelled = {
            if (replaced && written == 2L && ++checks == 3) revise()
            false
        }).onPublished { file, _ -> notified.add(file) }
        val result = runCatching { client.unzip(archive, destination, "result") }
        assertTrue(changed)
        if (replaced) assertArrayEquals(older, previous.readBytes())
        assertArrayEquals(newer, archive.readBytes())
        ZipFile(archive).use {
            assertEquals("new", it.getInputStream(it.getEntry("first.txt")).reader().readText())
            assertEquals("unchanged", it.getInputStream(it.getEntry("last.txt")).reader().readText())
        }
        val actual = published.resolve("first.txt").takeIf { it.isFile }?.readText()
        assertTrue("source=new, published=$actual, success=${result.isSuccess}, notifications=${notified.size}",
            result.exceptionOrNull() is IOException)
        assertFalse(published.exists())
        assertTrue(destination.listFiles()!!.isEmpty())
        assertTrue(notified.isEmpty())
        assertTrue(client.listTrash().isEmpty())
    }
}
