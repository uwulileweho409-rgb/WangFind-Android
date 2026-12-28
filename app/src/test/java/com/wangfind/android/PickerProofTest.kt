package com.wangfind.android

import android.app.Application
import android.net.Uri
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Page
import com.wangfind.android.model.UiState
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Isolate the platform handoff contract using opaque synthetic content URIs. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
class PickerProofTest {
    private val root = "/storage/synthetic"
    private val first = Entry("$root/A.pdf", "A.pdf", size = 41, modified = 940,
        mime = "application/pdf", identity = "3:100", confirmed = 2000)
    private val second = first.copy(path = "$root/B.pdf", name = "B.pdf", identity = "3:101")
    private val rows = listOf(first, second)
    private val selected = rows.map(Entry::path).toSet()
    private val active = UiState(
        page = Page.SEARCH, query = "pdf", granted = true, roots = mapOf(root to "合成卷"),
        items = rows, selected = selected, picking = true, canPickMany = true
    )
    private val uris = listOf("a", "b").map { Uri.parse("content://test.documents/document/$it") }
    private val batch = Event.Transfer(uris, "application/pdf", Event.Kind.PICK, 9, pickProof = rows)

    private fun changedEntries() = listOf(
        first.copy(path = "$root/moved/A.pdf"),
        first.copy(identity = "3:200"),
        first.copy(root = "/storage/changed"),
        first.copy(size = 42),
        first.copy(modified = 941),
        first.copy(dir = true),
        first.copy(pending = true),
        first.copy(incompatible = true)
    )

    @Test fun refreshingRowsRetainsOnlySelectionsForUnchangedObjects() {
        val refreshed = listOf(second, first.copy(confirmed = first.confirmed + 500))
        assertEquals(selected, active.retainedSelection(refreshed))
        assertEquals(emptySet<String>(), active.retainedSelection(emptyList()))
        assertEquals(setOf(first.path), active.retainedSelection(listOf(first)))
        for (changed in changedEntries()) {
            val next = listOf(changed, second)
            assertEquals(setOf(second.path), active.retainedSelection(next))
            assertEquals(setOf(second.path), active.copy(picking = false).retainedSelection(next))
        }
    }

    @Test fun versionComparisonRejectsAnUnverifiableRefreshAndAChangedPickerType() {
        val anonymous = first.copy(identity = "")
        val unknown = active.copy(items = listOf(anonymous, second))
        assertEquals(setOf(second.path), unknown.retainedSelection(listOf(anonymous.copy(), second)))
        val differentType = first.copy(mime = "image/jpeg")
        assertEquals(setOf(second.path), active.retainedSelection(listOf(differentType, second)))
        assertFalse(batch.allowedIn(active.copy(items = listOf(differentType, second)), 9) { true })
        assertTrue(active.copy(granted = false).retainedSelection(rows).isEmpty())
    }

    @Test fun bufferedPickerResultRequiresTheSameLiveGrantSelectionAndObjects() {
        assertTrue(batch.allowedIn(active, 9) { true })
        assertFalse(batch.allowedIn(active, 10) { true })
        assertFalse(batch.allowedIn(active, 9) { false })
        assertFalse(batch.allowedIn(active.withoutAccess(), 9) { true })
        assertFalse(batch.allowedIn(active.copy(roots = emptyMap()), 9) { true })
        assertFalse(batch.allowedIn(active.copy(picking = false), 9) { true })
        assertFalse(batch.allowedIn(active.copy(canPickMany = false), 9) { true })
        assertFalse(batch.allowedIn(active.copy(selected = emptySet()), 9) { true })
        assertFalse(batch.allowedIn(active.copy(selected = setOf(first.path)), 9) { true })
        assertFalse(batch.allowedIn(active.copy(items = listOf(second)), 9) { true })
        for (changed in changedEntries()) {
            assertFalse(batch.allowedIn(active.copy(items = listOf(changed, second)), 9) { true })
        }
    }

    @Test fun oneSelectionCannotAuthorizeAdditionalDocumentsOrRepeatedEvidence() {
        val single = active.copy(canPickMany = false, selected = setOf(first.path))
        val one = batch.copy(uris = uris.take(1), pickProof = listOf(first))
        assertTrue(one.allowedIn(single, 9) { true })
        assertFalse(one.allowedIn(single.copy(selected = setOf(second.path)), 9) { true })
        assertFalse(one.copy(uris = uris).allowedIn(single, 9) { true })
        assertFalse(batch.copy(pickProof = emptyList()).allowedIn(active, 9) { true })
        assertFalse(batch.copy(uris = uris.take(1)).allowedIn(active, 9) { true })
        assertFalse(batch.copy(pickProof = listOf(first, first)).allowedIn(active, 9) { true })
        for (kind in listOf(Event.Kind.OPEN, Event.Kind.SHARE)) {
            val ordinary = one.copy(kind = kind, pickProof = emptyList())
            assertFalse(ordinary.allowedIn(single, 9) { true })
            assertTrue(ordinary.allowedIn(single.copy(picking = false), 9) { true })
            assertFalse(ordinary.allowedIn(single.copy(picking = false), 9) { false })
        }
    }

    @Test fun matchingPathAndProofCannotMakeAnIneligibleRowPickable() {
        for (blocked in listOf(first.copy(dir = true), first.copy(pending = true),
            first.copy(incompatible = true))) {
            val invalid = listOf(blocked, second)
            val event = batch.copy(pickProof = invalid)
            assertFalse(event.allowedIn(active.copy(items = invalid), 9) { true })
        }
    }
}
