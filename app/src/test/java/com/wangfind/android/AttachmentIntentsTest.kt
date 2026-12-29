package com.wangfind.android

import android.app.Application
import android.content.Intent
import android.net.Uri
import com.wangfind.android.model.MAX_ATTACHMENTS
import com.wangfind.android.storage.AttachmentTypes
import com.wangfind.android.storage.FileFacts
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
class AttachmentIntentsTest {
    private val authority = "test.documents"
    private val first = Uri.parse("content://test.documents/document/one")
    private val second = Uri.parse("content://test.documents/document/two")
    private val pair = listOf(first, second)
    private val types = listOf("text/plain", "application/pdf")

    private fun request(base: String? = "*/*", vararg extras: String) =
        Intent(Intent.ACTION_GET_CONTENT).setType(base).putExtra(Intent.EXTRA_MIME_TYPES, extras)

    @Test fun restrictiveTypeAndAlternativesIntersectAndPreserveAllValidValues() {
        assertEquals(listOf("application/pdf"),
            AttachmentRequest.from(request("application/*", "TEXT/PLAIN", "Application/PDF"))!!.types)
        assertEquals(listOf("text/plain"),
            AttachmentRequest.from(request("text/plain; charset=utf-8", "*/*", "text/*", "invalid"))!!.types)
        assertEquals(listOf("image/png", "image/jpeg"),
            AttachmentRequest.from(request("image/*", "image/png", "image/jpeg"))!!.types)
        val many = Array(64) { "application/x-item-$it" }
        assertEquals(many.toList(), AttachmentRequest.from(request("*/*", *many))!!.types)
    }

    @Test fun malformedOrDisjointRestrictionsDoNotWidenToAllFiles() {
        assertNull(AttachmentRequest.from(request("image/*", "audio/mpeg")))
        assertNull(AttachmentRequest.from(request("text/plain", "image/gif", "foobar")))
        assertNull(AttachmentRequest.from(request("*/*", "x", "a/b/c", "*/pdf", "*")))
        assertNull(AttachmentRequest.from(request("*/*").putExtra(Intent.EXTRA_MIME_TYPES, 7)))
        assertNull(AttachmentRequest.from(request("invalid", "text/plain")))
        assertNull(AttachmentRequest.from(Intent(Intent.ACTION_SEND).setType("text/plain")))
        assertNull(AttachmentRequest.from(request("*/*", *Array(513) { "image/png" })))
        assertNull(AttachmentTypes.normalize("text/plain\nmore"))
    }

    @Test fun noCallerSpecificRulesAndMultipleIsOptIn() {
        val base = Intent(Intent.ACTION_GET_CONTENT).setType("*/*")
        assertEquals(AttachmentRequest(false, listOf("*/*")), AttachmentRequest.from(base))
        val typed = request(null, "text/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        assertEquals(AttachmentRequest(true, listOf("text/*")), AttachmentRequest.from(typed))
        assertEquals(AttachmentRequest(false, listOf("video/*")), AttachmentRequest.from(request("video/*")))
        assertTrue(AttachmentTypes.accepts(listOf("text/*"), "TEXT/PLAIN"))
        assertFalse(AttachmentTypes.accepts(listOf("image/*"), "video/mp4"))
    }

    @Test fun pickOneHasDataAndOnlyOneTemporaryReadGrant() {
        val result = Event.Transfer(listOf(first), "text/plain", Event.Kind.PICK, 1).readIntent(authority)
        assertNull(result.action)
        assertEquals(first, result.data)
        assertEquals("text/plain", result.type)
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, result.flags)
        assertEquals(1, result.clipData!!.itemCount)
        assertEquals(first, result.clipData!!.getItemAt(0).uri)
        assertNull(result.extras)
    }

    @Test fun pickManyReturnsAllUrisWithSpecificClipTypesAndNoStreamsOrRawPaths() {
        val result = Event.Transfer(pair, "*/*", Event.Kind.PICK, 2, clipTypes = types).readIntent(authority)
        assertNull(result.action)
        assertNull(result.data)
        assertEquals("*/*", result.type)
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, result.flags)
        assertFalse(result.hasExtra(Intent.EXTRA_STREAM))
        val clip = result.clipData!!
        assertEquals(pair, List(clip.itemCount) { clip.getItemAt(it).uri })
        assertEquals(types, List(clip.description.mimeTypeCount) { clip.description.getMimeType(it) })
        for (i in pair.indices) {
            assertNull(clip.getItemAt(i).intent)
            assertNull(clip.getItemAt(i).text)
        }
    }

    @Suppress("DEPRECATION")
    @Test fun onlyUserInitiatedSharesHaveStreamsAndDataMatchesClipOrder() {
        val one = Event.Transfer(listOf(first), "text/plain", Event.Kind.SHARE, 1).readIntent(authority)
        assertEquals(Intent.ACTION_SEND, one.action)
        assertEquals(first, one.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
        assertEquals(first, one.clipData!!.getItemAt(0).uri)
        val other = Event.Transfer(pair, "*/*", Event.Kind.SHARE, 1, clipTypes = types).readIntent(authority)
        assertEquals(Intent.ACTION_SEND_MULTIPLE, other.action)
        assertEquals(pair, other.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM))
        assertEquals(pair, List(2) { other.clipData!!.getItemAt(it).uri })
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, other.flags)
        val view = Event.Transfer(listOf(second), "application/pdf", Event.Kind.OPEN, 1).readIntent(authority)
        assertEquals(Intent.ACTION_VIEW, view.action)
        assertEquals(second, view.data)
    }

    @Test fun neverGrantAnUnselectedDirectoryOrExternalUri() {
        for (invalid in listOf(emptyList(), listOf(first, first), listOf(Uri.parse("file:///sample")),
            listOf(Uri.parse("content://different.documents/document/one")),
            listOf(Uri.parse("content://test.documents/tree/directory")),
            List(MAX_ATTACHMENTS + 1) { Uri.parse("content://test.documents/document/$it") })) {
            assertThrows(IllegalArgumentException::class.java) {
                Event.Transfer(invalid, "*/*", Event.Kind.PICK, 0).readIntent(authority)
            }
        }
    }

    @Test fun mediaFamiliesStayDiscoverableAndMixedListsRemainGeneral() {
        assertEquals("image/*", AttachmentTypes.common(listOf("image/jpeg", "image/png")))
        assertEquals("*/*", AttachmentTypes.common(types))
        assertEquals("application/pdf", AttachmentTypes.common(listOf("application/pdf", "application/pdf")))
        assertEquals("text/csv", FileFacts.mime("表格.CSV"))
        assertEquals("image/heic", FileFacts.mime("照片.HEIC"))
        assertEquals("application/msword", FileFacts.mime("报告.doc"))
        assertEquals("text/markdown", FileFacts.mime("说明.md"))
    }
}
