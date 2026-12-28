package com.wangfind.android.preview

import com.wangfind.android.ops.ArchiveItem
import java.nio.charset.Charset
import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PreviewPolicyTest {
    private fun text(bytes: ByteArray) = decodeText(bytes.inputStream())

    @Test fun scriptsAreDisplayedAsTextAndPackagesAreOnlyArchives() {
        assertEquals(Format.TEXT, formatFor("page.html", "text/html"))
        assertEquals(Format.TEXT, formatFor("view.SVG", "image/svg+xml"))
        assertEquals(Format.ARCHIVE, formatFor("APP.APK", "application/vnd.android.package-archive"))
        assertEquals(Format.ARCHIVE, formatFor("a.jar", "application/java-archive"))
        assertEquals(Format.PDF, formatFor("无扩展名", "application/pdf"))
        assertEquals(Format.IMAGE, formatFor("图片.WEBP", "application/octet-stream"))
        assertEquals(Format.UNSUPPORTED, formatFor("file.docx", "application/octet-stream"))
    }

    @Test fun supportsChineseBomAndLegacyEncodings() {
        val title = "毕业设计"
        val utf8 = text(("\uFEFF" + title).toByteArray())
        assertEquals("UTF-8", utf8.charset)
        assertEquals(listOf(title), utf8.blocks)
        for (charset in listOf(Charsets.UTF_16BE, Charsets.UTF_16LE)) {
            val decoded = text(("\uFEFF" + title).toByteArray(charset))
            assertEquals(charset.name(), decoded.charset)
            assertEquals(listOf(title), decoded.blocks)
        }
        val legacy = text(title.toByteArray(Charset.forName("GB18030")))
        assertEquals("GB18030", legacy.charset)
        assertEquals(listOf(title), legacy.blocks)
    }

    @Test fun truncatedDecodingStopsBeforeBrokenCodePointsAndReadsOneExtraByte() {
        val short = decodeText("甲乙丙".byteInputStream(), 4)
        assertEquals(listOf("甲"), short.blocks)
        assertTrue(short.truncated)
        val stream = ByteArray(TEXT_BYTES * 2) { 65 }.inputStream()
        val large = decodeText(stream)
        assertEquals(TEXT_BYTES - 1, stream.available())
        assertEquals(TEXT_BYTES, large.blocks.sumOf { it.length })
        assertTrue(large.truncated)
        assertFalse(decodeText("1234".byteInputStream(), 4).truncated)
    }

    @Test fun emptyFilesRemainValidButBinaryAndMalformedDataFailClosed() {
        assertTrue(text(byteArrayOf()).blocks.isEmpty())
        assertThrows(PreviewProblem::class.java) { text(byteArrayOf(65, 0, 66)) }
        assertThrows(PreviewProblem::class.java) { text(byteArrayOf(-17, -69, -65, -1)) }
        assertThrows(PreviewProblem::class.java) { text(byteArrayOf(-1, -2, 0, 0, 65, 0, 0, 0)) }
    }

    @Test fun chunksCapLongParagraphsAndLineCountsWithoutSplittingSurrogates() {
        val mixed = "a".repeat(2047) + "📕" + "\r\n".repeat(290) + "测试行\n".repeat(1_000)
        val decoded = text(mixed.toByteArray())
        assertEquals(mixed.replace("\r\n", "\n"), decoded.blocks.joinToString(""))
        for (part in decoded.blocks) {
            assertTrue(part.length <= 2049)
            assertTrue(part.count { it == '\n' } <= 80)
            assertFalse(part.first().isLowSurrogate())
            assertFalse(part.last().isHighSurrogate())
        }
    }

    @Test fun imageAndPdfBoundsLimitDecodedAllocationEvenForTallOrWidePages() {
        val limit = pixelBudget(24L * 1024 * 1024)
        val cases = listOf(1 to 1, 1000 to 2000, 12_001 to 91, 300_000 to 300_000, 1 to 300_000)
        for ((w, h) in cases) {
            val sample = imageSample(w, h, limit)
            assertEquals(0, sample and (sample - 1))
            val width = (w + sample - 1) / sample
            val height = (h + sample - 1) / sample
            assertTrue(width <= SIDE_LIMIT && height <= SIDE_LIMIT && width.toLong() * height <= limit)
            val (pdfWidth, pdfHeight) = pdfSize(w, h, limit)
            assertTrue(pdfWidth in 1..SIDE_LIMIT && pdfHeight in 1..SIDE_LIMIT)
            assertTrue(pdfWidth.toLong() * pdfHeight <= limit)
        }
        assertThrows(PreviewProblem::class.java) { imageSample(Int.MAX_VALUE, 10, limit) }
        assertThrows(PreviewProblem::class.java) { pdfSize(0, 10, limit) }
        assertEquals(3_750_000, pixelBudget(Long.MAX_VALUE))
    }

    @Test fun thumbnailBudgetBoundsPanoramasAsWellAsOrdinaryCameraImages() {
        val edge = 192
        for ((w, h) in listOf(1 to 1, 192 to 192, 4096 to 8192, 15000 to 91, 17 to 300000)) {
            val sample = imageSample(w, h, edge * edge, edge)
            assertTrue((w + sample - 1) / sample in 1..edge)
            assertTrue((h + sample - 1) / sample in 1..edge)
            assertEquals(0, sample and (sample - 1))
        }
        assertThrows(PreviewProblem::class.java) { imageSample(1, 1, 1, 0) }
    }

    @Test fun archiveNavigationSynthesizesMissingFoldersAndSearchesAcrossSubtrees() {
        val entries = listOf(
            ArchiveItem("资料/中文/毕业设计.PDF", 10, false),
            ArchiveItem("资料/数据.txt", 15, false),
            ArchiveItem("资料/中文/", 0, true),
            ArchiveItem("a.zip", 17, false),
            ArchiveItem("空文件夹/", 0, true)
        )
        assertEquals(3, archiveRows(entries, "", "").size)
        assertEquals(listOf("资料/中文/", "资料/数据.txt"), archiveRows(entries, "资料/", "").map { it.path })
        assertEquals("资料/中文/毕业设计.PDF", archiveRows(entries, "空文件夹/", "pdf").single().path)
        assertEquals(3, archiveRows(entries, "", "资料").size)
        assertEquals("资料/中文/", parentFolder(entries.first().path))
        assertEquals("资料/", parentFolder("资料/中文/"))
        assertEquals("", parentFolder("资料/"))
        assertTrue(archiveRows(entries, "空文件夹/", "").isEmpty())
    }

    @Test fun archiveQueriesOfferCooperativeCancellation() {
        val entries = List(20_000) { ArchiveItem("文件/$it.md", it.toLong(), false) }
        var checks = 0
        assertThrows(CancellationException::class.java) {
            archiveRows(entries, "", "md") { if (++checks == 3) throw CancellationException() }
        }
        assertEquals(3, checks)
    }
}
