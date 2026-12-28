package com.wangfind.android.jobs

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.MatrixCursor
import android.net.Uri
import android.provider.OpenableColumns
import com.wangfind.android.WangFind
import com.wangfind.android.storage.Volumes
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.FileSystemException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Exercise the real resolver metadata query, queue and staged writer in the synthetic volumes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = WangFind::class)
class DocumentImportSafetyTest : QueueGrantFixture() {
    class Document : ContentProvider() {
        var length: Long? = null
        override fun onCreate() = true
        override fun getType(uri: Uri) = "application/octet-stream"
        override fun query(
            uri: Uri, projection: Array<out String>?, selection: String?,
            selectionArgs: Array<out String>?, sortOrder: String?
        ): MatrixCursor {
            val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
            return MatrixCursor(columns).apply {
                addRow(columns.map {
                    when (it) {
                        OpenableColumns.DISPLAY_NAME -> "文档.bin"
                        OpenableColumns.SIZE -> length
                        else -> null
                    }
                }.toTypedArray())
            }
        }

        override fun insert(uri: Uri, values: ContentValues?): Uri = error("read only")
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
            error("read only")
        override fun update(
            uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?
        ): Int = error("read only")
    }

    private val uri = Uri.parse("content://com.wangfind.synthetic.import/document/one")
    private val target get() = File(card, "文档.bin")
    private lateinit var provider: Document
    private val closes = AtomicInteger()
    private val visibleAtClose = AtomicBoolean()

    @Before fun registerDocument() {
        val info = ProviderInfo().apply { authority = requireNotNull(uri.authority) }
        provider = Robolectric.buildContentProvider(Document::class.java).create(info).get()
    }

    private suspend fun receive(
        bytes: ByteArray, size: Long?, afterClose: () -> Unit = {}
    ): OpResult = coroutineScope {
        provider.length = size
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) {
            object : ByteArrayInputStream(bytes) {
                override fun close() {
                    super.close()
                    closes.incrementAndGet()
                    if (target.exists()) visibleAtClose.set(true)
                    afterClose()
                }
            }
        }
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.results.first() }
        }
        val destination = MutationScope.captureDirectory(card, Volumes.list(app))
        assertTrue(queue.submit(Command.Incoming(card, uri, destination)))
        result.await().also {
            assertNull(queue.collision.value)
            assertNull(queue.retry.value)
            assertEquals(1, closes.get())
            assertFalse("closed input must precede publication", visibleAtClose.get())
        }
    }

    private fun rejected(result: OpResult) {
        assertTrue(result.failed)
        assertNull(result.location)
        assertTrue(card.listFiles()!!.isEmpty())
    }

    @Test fun shortDocumentWithNormalEofNeverPublishesItsPrefix() = runBlocking {
        val original = original("complete.bin")
        val contents = original.readBytes()
        rejected(receive(contents.copyOf(contents.size - 1), contents.size.toLong()))
        assertArrayEquals(contents, original.readBytes())
    }

    @Test fun extraBytesBeyondTheDeclaredLengthCannotBecomeAPublishedDocument() = runBlocking {
        rejected(receive(byteArrayOf(1), 0L))
    }

    @Test fun explicitlyEmptyDocumentIsValidAndClosesBeforePublication() = runBlocking {
        val result = receive(byteArrayOf(), 0L)
        assertFalse(result.failed)
        assertEquals(target, result.location)
        assertTrue(target.isFile)
        assertEquals(0L, target.length())
    }

    @Test fun unknownSizeUsesEofAndStillWaitsForSuccessfulClose() = runBlocking {
        val bytes = ByteArray(145_000) { (it % 73).toByte() }
        val result = receive(bytes, null)
        assertFalse(result.failed)
        assertEquals(target, result.location)
        assertArrayEquals(bytes, target.readBytes())
    }

    @Test fun providerFailureAtCloseCannotLeaveAnApparentlyCompleteFile() = runBlocking {
        val bytes = "synthetic".toByteArray()
        rejected(receive(bytes, bytes.size.toLong()) { throw IOException("incomplete transfer") })
    }

    @Test fun lowSpaceReportedAtClosePreservesTheExistingSibling() = runBlocking {
        val kept = File(card, "unchanged.bin").apply { writeText("synthetic") }
        val result = receive(byteArrayOf(1, 2, 3), null) {
            throw FileSystemException("synthetic", null, "No space left on device")
        }
        assertTrue(result.failed)
        assertNull(result.location)
        assertEquals(listOf(kept), card.listFiles()!!.toList())
        assertEquals("synthetic", kept.readText())
    }
}
