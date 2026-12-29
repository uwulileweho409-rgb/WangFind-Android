package com.wangfind.android.ops

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** On some runtimes ZipFile reuses a central directory held by another open reader. */
class ArchiveDirectoryConsistencyTest {
    @get:Rule val temp = TemporaryFolder()

    private data class Item(val name: String, val text: String) {
        val bytes get() = text.toByteArray()
        val crc get() = CRC32().apply { update(bytes) }.value
    }

    private val old = listOf(Item("初稿.txt", "资料甲"), Item("终稿.txt", "资料乙"))
    private val renamed = listOf(Item("原稿.txt", "资料甲"), old.last())
    private val swapped = listOf(Item("终稿.txt", "资料甲"), Item("初稿.txt", "资料乙"))
    private val overlap = listOf(Item("终稿.txt", "资料甲"), Item("原稿.txt", "资料乙"))
    private val edited = listOf(Item("初稿.txt", "资料丙"), old.last())

    @Test fun listAfterRenameCannotShowTheOldName() = exercise(renamed, list = true)
    @Test fun unpackAfterRenameCannotPublishTheOldName() = exercise(renamed, list = false)
    @Test fun listAfterSwapMustMatchTheNamesAndCrcsTogether() = exercise(swapped, list = true)
    @Test fun unpackAfterSwapCannotAttachTheRightDataToTheWrongName() = exercise(swapped, list = false)
    @Test fun listAfterPartialNameOverlapRejectsAStaleDirectory() = exercise(overlap, list = true)
    @Test fun unpackAfterPartialNameOverlapCannotReuseTheFirstOffset() = exercise(overlap, list = false)
    @Test fun listAfterEditingBytesAtTheSameNameCannotReturnAnOldCrc() = exercise(edited, list = true)
    @Test fun unpackAfterEditingBytesAtTheSameNameRequiresACurrentCrc() = exercise(edited, list = false)

    private fun archive(items: List<Item>, method: Int): ByteArray = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { zip ->
            for (item in items) {
                zip.putNextEntry(ZipEntry(item.name).apply {
                    time = 1_704_067_200_000L
                    this.method = method
                    if (method == ZipEntry.STORED) {
                        size = item.bytes.size.toLong()
                        crc = item.crc
                    }
                })
                zip.write(item.bytes)
                zip.closeEntry()
            }
        }
    }.toByteArray()

    private fun exercise(current: List<Item>, list: Boolean) {
        val volume = temp.newFolder("volume").canonicalFile
        val receipts = temp.newFolder("private").canonicalFile
        val method = if (current == renamed) ZipEntry.DEFLATED else ZipEntry.STORED
        val first = archive(old, method)
        val latest = archive(current, method)
        assertEquals(first.size, latest.size)
        assertFalse(first.contentEquals(latest))
        val source = File(volume, "资料.zip").apply { writeBytes(first) }
        val before = source.toPath().stat()
        val target = File(volume, "展开")
        val published = mutableListOf<File>()
        val client = FileOps(listOf(volume), receipts).onPublished { file, _ -> published.add(file) }

        fun verifySource() {
            assertTrue(before.matches(source.toPath().stat()))
            assertArrayEquals(latest, source.readBytes())
            assertTrue(receipts.listFiles()!!.isEmpty())
            assertTrue(volume.listFiles()!!.none { it.name.startsWith(WORK) })
        }

        fun checkListing(items: List<ArchiveItem>) {
            assertEquals(current.map { it.name }, items.map { it.path })
            assertEquals(current.map { it.crc }, items.map { it.crc })
            assertEquals(current.map { it.bytes.size.toLong() }, items.map { it.size })
            assertTrue(items.all { it.method == method && !it.directory })
        }

        fun checkOutput(folder: File) {
            assertTrue(folder.isDirectory)
            val files = current.map { File(folder, it.name) }
            assertEquals(files.toSet(), folder.listFiles()!!.toSet())
            assertEquals(files.size, published.size)
            assertEquals(files.toSet(), published.toSet())
            for ((file, item) in files.zip(current)) {
                assertTrue(file.isFile)
                assertArrayEquals(item.name, item.bytes, file.readBytes())
            }
        }

        ZipFile(source).use { reader ->
            assertEquals(old.map { it.name }, reader.entries().asSequence().map { it.name }.toList())
            source.writeBytes(latest)
            Files.setLastModifiedTime(source.toPath(), before.lastModifiedTime())
            verifySource()
            // This independent stream reads the rewritten local headers and payloads.
            ZipInputStream(source.inputStream()).use { input ->
                for (item in current) {
                    assertEquals(item.name, checkNotNull(input.nextEntry).name)
                    assertArrayEquals(item.bytes, input.readBytes())
                }
                assertNull(input.nextEntry)
            }
            val response = runCatching {
                if (list) checkListing(client.listArchive(source))
                else {
                    assertEquals(target, client.unzip(source, volume, target.name))
                    checkOutput(target)
                }
            }
            verifySource()
            val error = response.exceptionOrNull()
            if (error != null && error !is IOException) throw error
            if (error != null) assertFalse(error.message.isNullOrBlank())
            if (list || error != null) {
                assertFalse(target.exists())
                assertTrue(published.isEmpty())
                assertEquals(setOf(source), volume.listFiles()!!.toSet())
            }
        }
        // A refused stale reader must not strand the public name or poison a retry.
        published.clear()
        val reopened = FileOps(listOf(volume), receipts).onPublished { file, _ -> published.add(file) }
        checkListing(reopened.listArchive(source))
        val retry = if (target.exists()) File(volume, "重试") else target
        assertEquals(retry, reopened.unzip(source, volume, retry.name))
        checkOutput(retry)
        verifySource()
    }
}
