package com.wangfind.android.storage

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TreeGrantTest {
    private val root = File("/synthetic")
    private val volume = Volume(root, "模拟卷", "external_primary")

    @Test fun aDocumentTreeGrantMustNotExposeStorageRootsOrTheWholeDownloadsFolder() {
        assertTrue(ReadOnlyDocuments.blockTreeGrant(root, volume))
        for (dir in listOf("Download", "downloads", "ANDROID")) {
            assertTrue(ReadOnlyDocuments.blockTreeGrant(File(root, dir), volume))
        }
        assertFalse(ReadOnlyDocuments.blockTreeGrant(File(root, "Download/论文"), volume))
        assertFalse(ReadOnlyDocuments.blockTreeGrant(File(root, "Documents"), volume))
    }
}
