package com.wangfind.android.ui

import com.wangfind.android.chosenRows
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Page
import com.wangfind.android.model.UiState
import com.wangfind.android.withRows
import com.wangfind.android.withoutAccess
import org.junit.Assert.*
import org.junit.Test

/** Synthetic entries only. Exercise the evidence that actually feeds the bottom action bar. */
class SelectionSnapshotTest {
    private val first = Entry(
        "/synthetic/east/report.pdf", "report.pdf", size = 578, modified = 1234,
        identity = "3:42", root = "/synthetic", confirmed = 9010, mime = "application/pdf"
    )
    private val second = first.copy(path = "/synthetic/west/report.pdf", identity = "3:43")
    private val other = first.copy(path = "/synthetic/north/report.pdf", identity = "3:44")
    private val ticket = Entry(
        "slot-001", first.name, identity = "slot-001", evidence = first.path,
        seen = 7000, size = first.size
    )

    private fun selected(vararg entries: Entry) = UiState(
        granted = true, accessSession = 4, roots = mapOf(first.root to "测试卷"),
        page = Page.SEARCH, items = entries.toList(), selected = entries.mapTo(linkedSetOf()) { it.path }
    )

    private fun assertCleared(state: UiState) {
        assertTrue(state.selected.isEmpty())
        assertTrue(state.offPage.isEmpty())
        assertTrue(state.chosenRows().isEmpty())
    }

    @Test fun sameBasenamesSurviveEmptyAndReorderedPagesWithoutRebindingOrDuplication() {
        val before = selected(first, second)
        val away = before.withRows(emptyList(), keepOutside = true)
        assertEquals(before.selected, away.selected)
        assertEquals(listOf(first, second), away.chosenRows())
        val fresh = second.copy(confirmed = second.confirmed + 1)
        val partial = away.withRows(listOf(other, fresh), keepOutside = true)
        assertEquals(listOf(first), partial.offPage)
        assertEquals(setOf(first, fresh), partial.chosenRows().toSet())
        val returned = partial.withRows(listOf(fresh, other, first), keepOutside = false)
        assertEquals(before.selected, returned.selected)
        assertTrue(returned.offPage.isEmpty())
        assertEquals(listOf(fresh, first), returned.chosenRows())
        assertCleared(away.withRows(listOf(other), keepOutside = false))
    }

    @Test fun samePathReplacementOrPendingFileIsNotSelectedAgainWhenTheOldRowReturns() {
        val away = selected(first).withRows(listOf(other), keepOutside = true)
        for (conflict in listOf(
            first.copy(identity = "3:777"), first.copy(identity = ""),
            first.copy(modified = 1235), first.copy(size = first.size + 1),
            first.copy(pending = true), first.copy(incompatible = true), first.copy(dir = true)
        )) {
            val invalid = away.withRows(listOf(conflict), keepOutside = true)
            assertCleared(invalid)
            assertCleared(invalid.withRows(listOf(first), keepOutside = true))
        }
    }

    @Test fun pendingIncompatibleAndUnboundRowsCannotBecomeHiddenSelections() {
        for (invalid in listOf(first.copy(identity = ""), first.copy(pending = true),
            first.copy(incompatible = true))) {
            assertCleared(selected(invalid).withRows(emptyList(), keepOutside = true))
            assertCleared(selected(invalid).withRows(listOf(invalid.copy()), keepOutside = true))
        }
    }

    @Test fun latePageAfterRevocationCannotCarryAnySelectionIntoAnotherGrant() {
        val mixed = selected(first, second).withRows(listOf(second), keepOutside = true)
        assertEquals(listOf(first), mixed.offPage)
        assertCleared(mixed.withoutAccess())
        val revoked = mixed.copy(granted = false)
        val late = revoked.withRows(listOf(second), keepOutside = true)
        assertCleared(late)
        assertCleared(late.copy(granted = true, accessSession = 5)
            .withRows(listOf(first, second), keepOutside = true))
    }

    @Test fun deselectedOffPageRowsNeverBecomeAdditionalActionTargets() {
        val away = selected(first, second).withRows(emptyList(), keepOutside = true)
        val onlySecond = away.copy(selected = setOf(second.path))
        assertEquals(listOf(second), onlySecond.chosenRows())
        val again = onlySecond.withRows(listOf(other), keepOutside = true)
        assertEquals(setOf(second.path), again.selected)
        assertEquals(listOf(second), again.offPage)
    }

    @Test fun physicalCommitRetiresOnlyTheBoundObjectEvenWhenItHasLeftThePage() {
        val away = selected(first, second).withRows(listOf(other), keepOutside = true)
        val unrelated = away.withRows(listOf(other), keepOutside = true, removed = first.copy(identity = "3:61"))
        assertEquals(listOf(first, second), unrelated.chosenRows())
        val retired = unrelated.withRows(listOf(other), keepOutside = true, removed = first.copy(confirmed = 9900))
        assertEquals(setOf(second.path), retired.selected)
        assertEquals(listOf(second), retired.chosenRows())
        val reissued = retired.withRows(listOf(first, second), keepOutside = false)
        assertEquals(listOf(second), reissued.chosenRows())
    }

    @Test fun trashSelectionRequiresTheSameSlotOriginalAndDeletionTime() {
        val away = selected(ticket).copy(page = Page.TRASH).withRows(emptyList(), keepOutside = true)
        assertEquals(listOf(ticket), away.chosenRows())
        assertEquals(listOf(ticket), away.withRows(listOf(ticket.copy()), keepOutside = false).chosenRows())
        for (changed in listOf(ticket.copy(evidence = second.path), ticket.copy(seen = ticket.seen + 1),
            ticket.copy(identity = "lost"))) {
            assertCleared(away.withRows(listOf(changed), keepOutside = true))
            assertEquals(listOf(ticket), away.withRows(emptyList(), keepOutside = true, removed = changed).chosenRows())
        }
        assertCleared(away.withRows(emptyList(), keepOutside = true, removed = ticket))
    }

    @Test fun pickerNeverExportsOffPageOrNewlyIncompatibleTargets() {
        val picker = selected(first, second).copy(picking = true, canPickMany = true)
        val one = picker.withRows(listOf(second), keepOutside = true)
        assertTrue(one.offPage.isEmpty())
        assertEquals(setOf(second.path), one.selected)
        assertEquals(listOf(second), one.chosenRows())
        assertCleared(one.withRows(listOf(second.copy(incompatible = true)), keepOutside = true))
        assertCleared(one.withRows(listOf(second.copy(mime = "text/plain")), keepOutside = true))
        assertCleared(one.withRows(emptyList(), keepOutside = true))
    }
}
