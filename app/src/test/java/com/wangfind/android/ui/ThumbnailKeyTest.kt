package com.wangfind.android.ui

import com.wangfind.android.model.Entry
import org.junit.Assert.*
import org.junit.Test

class ThumbnailKeyTest {
    private val photo = Entry(
        path = "/volume/DCIM/图片.jpg", name = "图片.jpg", size = 20345L, modified = 12345L,
        mime = "image/jpeg", kind = "图片", root = "/volume", identity = "12:46",
    )

    @Test fun cacheIdentityChangesWithEveryRelevantAttribute() {
        val key = checkNotNull(photo.thumbnailKey())
        for (other in listOf(
            photo.copy(root = "/volume/DCIM"), photo.copy(path = "/volume/DCIM/其他.jpg"),
            photo.copy(identity = "12:44"), photo.copy(size = 20400L), photo.copy(modified = 12346L),
        )) assertNotEquals(key, checkNotNull(other.thumbnailKey()))
    }

    @Test fun rejectIncompleteUnboundedRemoteOrUnverifiableImages() {
        listOf(
            photo.copy(pending = true), photo.copy(dir = true), photo.copy(size = 0),
            photo.copy(size = 41L shl 20), photo.copy(modified = 0L), photo.copy(identity = ""),
            photo.copy(path = "content://example/photo"), photo.copy(path = "/volume2/hijack.jpg"),
            photo.copy(mime = "image/svg+xml"), photo.copy(root = ""),
        ).forEach { assertNull(it.thumbnailKey()) }
    }
}
