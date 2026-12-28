package com.wangfind.android.preview

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PreviewDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun fixture(suffix: String, test: (File) -> Unit) {
        val file = File.createTempFile("wf-preview-", suffix, context.cacheDir)
        try {
            test(file)
        } finally {
            file.delete()
        }
    }

    @Test fun privatePathNeverPassesPublicPreviewAuthorization() = fixture(".txt") { file ->
        file.writeText("synthetic")
        val result = runBlocking { PreviewReader.read(context, file.path, 0) }
        assertTrue(result is Preview.Problem)
    }

    @Test fun panoramicBitmapIsDownsampled() = fixture(".png") { file ->
        Bitmap.createBitmap(4600, 64, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.RED)
            file.outputStream().use { assertTrue(compress(Bitmap.CompressFormat.PNG, 100, it)) }
            recycle()
        }
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            val image = PreviewReader.image(fd.fileDescriptor).bitmap
            assertTrue(image.width in 1..SIDE_LIMIT)
            assertEquals(Color.RED, image.getPixel(image.width / 2, image.height / 2))
            image.recycle()
        }
    }

    @Test fun thumbnailSamplingPreservesContentAndUsesSmallBounds() = fixture(".png") { file ->
        Bitmap.createBitmap(1800, 1000, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.BLUE)
            file.outputStream().use { assertTrue(compress(Bitmap.CompressFormat.PNG, 100, it)) }
            recycle()
        }
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            val image = PreviewReader.image(fd.fileDescriptor, 192 * 192, 192).bitmap
            assertTrue(image.width in 1..192 && image.height in 1..192)
            assertEquals(Color.BLUE, image.getPixel(image.width / 2, image.height / 2))
            image.recycle()
        }
    }

    @Test fun pdfRendersOnlyTheRequestedPageAndClampsStaleIndices() = fixture(".pdf") { file ->
        val colors = listOf(Color.RED, Color.BLUE)
        val pdf = PdfDocument()
        try {
            colors.forEachIndexed { index, color ->
                val info = PdfDocument.PageInfo.Builder(200, 300, index + 1).create()
                val page = pdf.startPage(info)
                page.canvas.drawColor(color)
                pdf.finishPage(page)
            }
            file.outputStream().use { pdf.writeTo(it) }
        } finally {
            pdf.close()
        }
        for (requested in listOf(-1, 1, 999)) {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                val result = PreviewReader.pdf(fd, requested)
                val expected = requested.coerceIn(0, 1)
                assertEquals(2, result.pages)
                assertEquals(expected, result.page)
                val image = result.bitmap
                assertEquals(colors[expected], image.getPixel(image.width / 2, image.height / 2))
                image.recycle()
            }
        }
    }
}
