package com.wangfind.android

import com.wangfind.android.model.*
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class StorageSessionTest {
    private val path = "/storage/main/Download/毕业设计.pdf"
    private val active = UiState(
        granted = true, roots = mapOf("/storage/main" to "合成"), path = "/storage/main/Download",
        page = Page.FILES, favorites = listOf(path), items = listOf(Entry(path, "毕业设计.pdf")),
        history = listOf("bysj"), query = "bysj", hints = mapOf(path to MatchHints(reason = "拼音")),
        ignored = listOf("/storage/main/test"), selected = setOf(path), tabs = listOf(path),
        usage = Usage(42L, 5L, 1, folders = listOf(path to 42L)), focusedPath = path, clipboard = 1,
        cut = true, retryTicketId = 41L, error = "private", loading = true, more = true,
        scan = Progress("scanning", path), job = Progress("moving", path), theme = ThemeMode.AMOLED,
        density = ListDensity.COMPACT, recordSearch = false
    )

    @Test fun revocationDropsAllFileDataAndKeepsOnlyAppearanceAndPickerFlags() {
        val redacted = active.copy(picking = true, canPickMany = true).withoutAccess()
        assertEquals(UiState(theme = ThemeMode.AMOLED, density = ListDensity.COMPACT,
            recordSearch = false, picking = true, canPickMany = true), redacted)
        assertFalse(redacted.toString().contains(path))
    }

    @Test fun actionsPreparedBeforeRevocationCannotBeReplayedEvenAfterRegrant() {
        for (event in listOf(Event.Preview(path, 7), Event.Path(path, 7), Event.Import(7))) {
            assertTrue(event.allowedIn(active, 7) { true })
            assertFalse(event.allowedIn(active, 7) { false })
            assertFalse(event.allowedIn(active.withoutAccess(), 7) { true })
            assertFalse(event.allowedIn(active, 8) { true })
            assertFalse(event.allowedIn(active.copy(roots = emptyMap()), 7) { true })
            assertFalse(event.allowedIn(active.copy(picking = true), 7) { true })
        }
        assertFalse(Event.Transfer(emptyList(), "text/plain", Event.Kind.SHARE, 7)
            .allowedIn(active, 7) { true })
    }

    @Test fun bufferedPathIsScopedToCurrentVolumesAndExcludesTraversal() {
        for (foreign in listOf("/storage/main2/data", "/storage/main/../card/data", "../data",
            "/storage/main/sub/./file", "/storage/main/x\u0000y")) {
            assertFalse(Event.Path(foreign, 7).allowedIn(active, 7) { true })
            assertFalse(Event.Preview(foreign, 7).allowedIn(active, 7) { true })
            assertFalse(PendingImport(File(foreign), 7).allowedIn(active, 7) { true })
        }
    }

    @Test fun documentPickerResultsCannotUseAnOldImportTarget() {
        val dest = PendingImport(File(active.path), 10)
        assertTrue(dest.allowedIn(active, 10) { true })
        assertFalse(dest.allowedIn(active, 11) { true })
        assertFalse(dest.allowedIn(active, 10) { false })
        assertFalse(dest.allowedIn(active.copy(roots = mapOf("/storage/sd" to "SD")), 10) { true })
        assertFalse(dest.allowedIn(active.copy(picking = true), 10) { true })
    }

    @Test fun anImportTargetCannotOutliveItsCurrentFolderEvenWithTheSameGrant() {
        val dest = PendingImport(File(active.path), 7)
        assertFalse(dest.allowedIn(active.copy(path = "/storage/main/Pictures"), 7) { true })
        assertFalse(dest.allowedIn(active.copy(page = Page.SEARCH), 7) { true })
        assertTrue(dest.allowedIn(active, 7) { true })
    }

    @Test fun navigationAndPermissionPromptsStayUsableAfterRevocation() {
        for (event in listOf(Event.Permission, Event.Finish, Event.Message("权限已撤销"))) {
            assertTrue(event.allowedIn(active.withoutAccess(), 99) { error("Should not request storage") })
        }
    }

    @Test fun rapidInputAndInPlaceReplacementInvalidateQueuedSearchRows() {
        val item = active.items.first()
        val next = item.copy(path = item.path + "-other")
        val displayed = active.copy(page = Page.SEARCH, items = listOf(item, next))
        assertTrue(displayed.hasCurrentRows(listOf(item)))
        assertTrue(displayed.hasCurrentRows(listOf(next, item)))
        assertFalse(displayed.copy(items = emptyList(), loading = true).hasCurrentRows(listOf(item)))
        assertFalse(displayed.copy(items = listOf(item.copy(identity = "new"))).hasCurrentRows(listOf(item)))
        assertFalse(displayed.hasCurrentRows(listOf(next, item.copy(modified = 12))))
        assertFalse(displayed.withoutAccess().hasCurrentRows(listOf(item)))
    }
}
