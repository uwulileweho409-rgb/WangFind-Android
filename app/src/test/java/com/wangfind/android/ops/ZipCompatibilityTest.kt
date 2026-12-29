package com.wangfind.android.ops

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.nio.file.FileAlreadyExistsException
import java.util.concurrent.CancellationException
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ZipCompatibilityTest {
    @get:Rule val temp = TemporaryFolder()

    private data class Member(val name: String, val bytes: ByteArray, val method: Int) {
        val crc get() = CRC32().apply { update(bytes) }.value
    }

    private val mixed = listOf(
        Member("资料/空目录/", byteArrayOf(), ZipEntry.STORED),
        Member("资料/空白.txt", byteArrayOf(), ZipEntry.STORED),
        Member("资料/笔记 #1+.md", "望寻\n第一行\n".toByteArray(), ZipEntry.DEFLATED),
        Member("原件.bin", ByteArray(4096) { (it * 31).toByte() }, ZipEntry.STORED)
    )
    private val longest = "档".repeat(21_845) // 65,535 UTF-8 bytes

    private fun archive(
        members: List<Member> = mixed, comment: String = "", entryNote: String = ""
    ): ByteArray = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { zip ->
            zip.setComment(comment)
            for (item in members) {
                zip.putNextEntry(ZipEntry(item.name).apply {
                    time = 1_704_067_200_000L
                    method = item.method
                    this.comment = entryNote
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

    /** A legal single-volume ZIP64 footer with the central-directory offset in its 64-bit record. */
    private fun zip64(raw: ByteArray, comment: String): ByteArray {
        val end = raw.size - 22 - comment.toByteArray().size
        val original = ByteBuffer.wrap(raw).order(LITTLE_ENDIAN)
        assertEquals(0x06054b50, original.getInt(end))
        val count = original.getShort(end + 10).toLong()
        val bytes = original.getInt(end + 12).toLong()
        val offset = original.getInt(end + 16).toLong()
        assertEquals(end.toLong(), offset + bytes)
        return ByteBuffer.allocate(raw.size + 76).order(LITTLE_ENDIAN).apply {
            put(raw, 0, end)
            putInt(0x06064b50).putLong(44).putShort(45).putShort(45)
            putInt(0).putInt(0).putLong(count).putLong(count).putLong(bytes).putLong(offset)
            putInt(0x07064b50).putInt(0).putLong(end.toLong()).putInt(1)
            put(raw, end, 16).putInt(-1).put(raw, end + 20, raw.size - end - 20)
        }.array()
    }

    @Test fun emptyArchiveCreatesOnlyAnEmptyFolder() =
        roundTrip(archive(emptyList()), emptyList(), "")

    @Test fun prefixedArchiveWithUnicodePathsStoredAndDeflatedEntries() =
        roundTrip("synthetic prefix\n".toByteArray() + archive(), mixed, "")

    @Test fun longestUtf8CommentAndMultiBlockCentralDirectory() =
        roundTrip(archive(comment = longest, entryNote = "x".repeat(20_000)), mixed, longest)

    @Test fun zip64LocatorBeforeTheLongestLegalComment() =
        roundTrip(zip64(archive(comment = longest), longest), mixed, longest)

    @Test fun aMemberCommentIsNotAZip64Locator() =
        roundTrip(archive(entryNote = "PK\u0006\u0007abcdefghijklmnop"), mixed, "")

    private fun roundTrip(raw: ByteArray, members: List<Member>, comment: String) {
        val volume = temp.newFolder("volume").canonicalFile
        val receipt = temp.newFolder("private").canonicalFile
        val input = File(volume, "课程.zip").apply { writeBytes(raw) }
        val before = input.toPath().stat()
        val folder = File(volume, "展开")
        val published = mutableListOf<File>()
        val ops = FileOps(listOf(volume), receipt).onPublished { file, _ ->
            assertTrue(folder.isDirectory)
            assertTrue(file.isFile)
            published.add(file)
        }
        // Keep a second reader open through both operations.
        ZipFile(input).use { zip ->
            assertEquals(comment, zip.comment.orEmpty())
            assertEquals(members.map { it.name }, zip.entries().asSequence().map { it.name }.toList())
            for (member in members) {
                val item = checkNotNull(zip.getEntry(member.name))
                assertEquals(member.method, item.method)
                assertArrayEquals(member.bytes, zip.getInputStream(item).use { it.readBytes() })
            }
            val listed = ops.listArchive(input)
            assertEquals(members.map { it.name }, listed.map { it.path })
            for ((item, expected) in listed.zip(members)) {
                assertEquals(expected.method, item.method)
                assertEquals(expected.crc, item.crc)
                assertEquals(expected.bytes.size.toLong(), item.size)
                assertEquals(expected.name.endsWith('/'), item.directory)
            }
            assertEquals(folder, ops.unzip(input, volume, folder.name))
        }
        verify(folder, members, published)
        assertTrue(before.matches(input.toPath().stat()))
        assertArrayEquals(raw, input.readBytes())
        assertEquals(setOf(input, folder), volume.listFiles()!!.toSet())
        assertTrue(receipt.listFiles()!!.isEmpty())
    }

    private fun verify(folder: File, members: List<Member>, published: List<File>) {
        assertTrue(folder.isDirectory)
        val files = members.filterNot { it.name.endsWith('/') }
        assertEquals(files.size, published.size)
        assertEquals(files.map { File(folder, it.name) }.toSet(), published.toSet())
        for (entry in members) {
            val child = File(folder, entry.name)
            if (entry.name.endsWith('/')) {
                assertTrue(child.isDirectory)
                assertTrue(child.listFiles()!!.isEmpty())
            } else {
                assertTrue(child.isFile)
                assertArrayEquals(entry.bytes, child.readBytes())
            }
        }
        if (members.isEmpty()) assertTrue(folder.listFiles()!!.isEmpty())
    }

    @Test fun cancellingBeforePublicationKeepsTheSourceAndCanRetry() = stop(Stop.CANCEL)
    @Test fun losingAccessBeforePublicationKeepsTheSourceAndCanRetry() = stop(Stop.DENY)
    @Test fun lateCollisionLeavesBothVersionsAndCanRetryUnderAnotherName() = stop(Stop.CONFLICT)

    private enum class Stop { CANCEL, DENY, CONFLICT }

    private fun stop(reason: Stop) {
        val raw = archive(comment = longest, entryNote = "n".repeat(20_000))
        fun run(label: String, interrupt: Int?): Int {
            val volume = temp.newFolder("volume-$label").canonicalFile
            val privateDir = temp.newFolder("private-$label").canonicalFile
            val input = File(volume, "download.zip").apply { writeBytes(raw) }
            val output = File(volume, "展开")
            val before = input.toPath().stat()
            val published = mutableListOf<File>()
            var checks = 0
            var written = false
            val client = FileOps(listOf(volume), privateDir, progress = {
                written = it.files == mixed.size.toLong()
            }, cancelled = {
                if (written && ++checks == interrupt) {
                    when (reason) {
                        Stop.CANCEL -> return@FileOps true
                        Stop.DENY -> throw SecurityException("synthetic revoke")
                        Stop.CONFLICT -> {
                            assertTrue(output.createNewFile())
                            output.writeText("other writer")
                        }
                    }
                }
                false
            }).onPublished { file, _ -> published.add(file) }
            val outcome = runCatching { client.unzip(input, volume, output.name) }
            assertTrue(written)
            assertTrue(before.matches(input.toPath().stat()))
            assertArrayEquals(raw, input.readBytes())
            if (interrupt == null) {
                assertEquals(output, outcome.getOrThrow())
                verify(output, mixed, published)
            } else {
                assertEquals(interrupt, checks)
                val failure = outcome.exceptionOrNull()
                when (reason) {
                    Stop.CANCEL -> assertTrue(failure is CancellationException)
                    Stop.DENY -> assertTrue(failure is SecurityException)
                    Stop.CONFLICT -> assertTrue(failure is FileAlreadyExistsException)
                }
                assertTrue(published.isEmpty())
                val collision = reason == Stop.CONFLICT
                assertEquals(if (collision) setOf(input, output) else setOf(input), volume.listFiles()!!.toSet())
                if (collision) assertEquals("other writer", output.readText())
                val retry = FileOps(listOf(volume), privateDir).onPublished { file, _ -> published.add(file) }
                val target = if (collision) File(volume, "副本") else output
                assertEquals(target, retry.unzip(input, volume, target.name))
                verify(target, mixed, published)
                if (collision) assertEquals("other writer", output.readText())
                assertArrayEquals(raw, input.readBytes())
                assertTrue(before.matches(input.toPath().stat()))
                assertTrue(volume.listFiles()!!.none { it.name.startsWith(WORK) })
            }
            assertTrue(privateDir.listFiles()!!.isEmpty())
            return checks
        }
        // Calibrate against an identical success so the stop occurs on the last
        // cancellation checkpoint after the last ZIP member, before publication.
        val last = run("control", null)
        assertTrue(last > 1)
        run("interrupted", last)
    }
}
