package com.wangfind.android.ui

import com.wangfind.android.model.Action
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Op
import com.wangfind.android.model.Page
import com.wangfind.android.model.UiState
import org.junit.Assert.*
import org.junit.Test

class PendingFilesTest {
    private val item = Entry("/test/论文.pdf", "论文.pdf", root = "/test", identity = "a", pending = true)
    private val other = Entry("/test/海报.png", "海报.png", root = "/test", identity = "b")
    private val screen = UiState(
        page = Page.SEARCH, query = "is:pending", granted = true, items = listOf(item),
        roots = mapOf("/test" to "合成存储"),
    )

    @Test fun noneOfTheOtherOperationsCanEscapeViaSingleOrMixedActions() {
        for (op in Op.entries) {
            val action = Action.Do(op, listOf(item))
            assertEquals(op.name, op == Op.LOCATE, action.allowedForPending(screen))
            assertFalse(op.name, action.allowedForPending(screen.copy(granted = false)))
            assertFalse(op.name, action.allowedForPending(screen.copy(picking = true)))
            assertFalse(op.name, action.allowedForPending(screen.copy(items = emptyList())))
            val mixed = action.copy(entries = listOf(item, other))
            assertFalse(op.name, mixed.allowedForPending(screen.copy(items = mixed.entries)))
        }
        assertFalse(item.canPreview())
        assertTrue(actionablePaths(screen.items, false).isEmpty())
        assertTrue(actionablePaths(screen.items, true).isEmpty())
    }

    @Test fun evenLocationChecksTheDisplayedVersionAndCompatibleType() {
        val locate = Action.Do(Op.LOCATE, listOf(item))
        assertFalse(locate.allowedForPending(screen.copy(items = listOf(item.copy(identity = "new")))))
        for (blocked in listOf(item.copy(dir = true), item.copy(incompatible = true))) {
            assertFalse(locate.copy(entries = listOf(blocked)).allowedForPending(screen.copy(items = listOf(blocked))))
        }
    }

    @Test fun openSheetsCannotActAfterAFileBecomesPendingOrGetsReplaced() {
        val ready = item.copy(pending = false)
        val list = listOf(ready, other)
        val blocked = listOf(
            listOf(item, other), listOf(ready.copy(identity = "changed"), other),
            listOf(ready.copy(size = 500), other), listOf(ready.copy(modified = 230), other),
            listOf(ready.copy(root = "/new"), other), listOf(other.copy(identity = "different")),
        )
        for (panel in listOf(Panel.Menu(list), Panel.Remove(list, false), Panel.Name(Naming.ZIP, list))) {
            assertNull(panel.targetConflict(list))
            assertNull(panel.targetConflict(list.reversed()))
            // The other member may be on the next page. The command still holds both.
            assertNull(panel.targetConflict(listOf(ready)))
            assertNull(panel.targetConflict(listOf(ready.copy(confirmed = 25), other)))
            for (changed in blocked) assertNotNull(panel.targetConflict(changed))
        }
        assertNotNull(Panel.Details(item).targetConflict(list))
        assertNull(Panel.Name(Naming.FILE).targetConflict(emptyList()))
        assertNull(Panel.View(null).targetConflict(emptyList()))
    }
}
