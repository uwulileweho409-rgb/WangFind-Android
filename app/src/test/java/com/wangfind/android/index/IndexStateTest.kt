package com.wangfind.android.index

import com.wangfind.android.model.Entry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IndexStateTest {
    private val root = "/test"
    private val old = Entry(
        path = "/test/old.pdf", name = "old.pdf", modified = 100L,
        size = 12L, identity = "vol:17", source = "微信", confidence = 90
    )

    @Test fun avoidsMarkingHistoryAsNewOnFirstOrInterruptedScan() {
        val baseline = mergeEntry(old, null, Scan(root, whole = true, ready = false), 2000L)
        assertTrue(baseline.baseline)
        assertEquals(100L, baseline.eventTime)
        assertEquals(2000L, baseline.seen)
        val copied = mergeEntry(old, null, Scan(root, whole = false, ready = true), 3000L)
        assertFalse(copied.baseline)
        assertEquals(3000L, copied.eventTime)
        val added = mergeEntry(old.copy(added = 500), null, Scan(root, true, false), 3000L)
        assertEquals(500L, added.eventTime)
    }

    @Test fun continuingDownloadKeepsDiscoveryAndCanLeaveTheBaseline() {
        val first = old.copy(id = 4, baseline = true, pending = true, seen = 1000L)
        val finished = mergeEntry(
            old.copy(source = "未知", confidence = 0, size = 4096L), first, Scan(root, false, true), 5500L
        )
        assertFalse(finished.pending || finished.baseline)
        assertEquals("微信", finished.source)
        assertEquals(4L, finished.id)
        assertEquals(1000L, finished.seen)
        assertEquals(5500L, finished.confirmed)
    }

    @Test fun sameSizeDoesNotEstablishIdentityOrTransferSource() {
        val renamed = old.copy(path = "/test/new.pdf", name = "new.pdf", source = "未知", confidence = 0)
        assertTrue(compatibleIdentity(old, renamed))
        assertFalse(compatibleIdentity(old, renamed.copy(identity = "vol:31")))
        assertFalse(compatibleIdentity(old, renamed.copy(modified = 500L)))
        assertFalse(compatibleIdentity(old.copy(identity = ""), renamed.copy(identity = "")))
        assertEquals("未知", mergeEntry(renamed, old, Scan(root, false, true), 5000L).source)
    }

    @Test fun folderTopNAccumulatesAncestorsAndKeepsPrefixSiblingsSeparate() {
        val reducer = FolderReducer(4)
        reducer.add("/test", "/test", 700L, 1)
        reducer.add("/test", "/test/a+", 60L, 1)
        reducer.add("/test", "/test/a", 10L, 1)
        reducer.add("/test", "/test/a/b/c", 70L, 2)
        reducer.add("/test", "/test/a2", 5L, 1)
        reducer.add("/usb", "/usb/docs", 100L, 4)
        assertEquals(
            listOf(
                FolderSize("/usb/docs", 100, 4),
                FolderSize("/test/a", 80, 3),
                FolderSize("/test/a/b", 70, 2),
                FolderSize("/test/a/b/c", 70, 2)
            ),
            reducer.results()
        )
    }

    @Test fun lexicalBoundariesDoNotInterpretUserWildcards() {
        assertTrue(isCleanPath("/a/100%_资料/最终版 '🙂'"))
        assertTrue(isCleanPath("/a/" + "x/".repeat(1000) + "end"))
        listOf("/", "", "relative", "/a/..", "/a//b", "/a/./b", "/a/../b", "/a/\u0000")
            .forEach { assertFalse(isCleanPath(it)) }
    }
}
