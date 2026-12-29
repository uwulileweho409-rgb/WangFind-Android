package com.wangfind.android

import com.wangfind.android.model.Entry
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CommittedRemovalTest {
    private val file = Entry("/synthetic/f.txt", "f.txt",
        root = "/synthetic", identity = "5:17", modified = 123, size = 9)

    @Test fun removalMatchesOnlyTheSameVisibleSourceVersion() {
        assertTrue(file.copy(confirmed = 99, source = "未知").matchesCommittedRemoval(file, false))
        assertFalse(file.copy(identity = "5:18").matchesCommittedRemoval(file, false))
        assertFalse(file.copy(identity = "").matchesCommittedRemoval(file, false))
        assertFalse(file.copy(size = 11).matchesCommittedRemoval(file, false))
        assertFalse(file.copy(modified = 124).matchesCommittedRemoval(file, false))
        assertFalse(file.copy(root = "/other").matchesCommittedRemoval(file, false))
        assertFalse(file.copy(path = "/synthetic/other.txt").matchesCommittedRemoval(file, false))
        assertFalse(file.matchesCommittedRemoval(file.copy(identity = ""), false))
    }

    @Test fun ordinaryAncestorEventDoesNotReloadDescendantButActualRemovalDoes() {
        val parent = "/synthetic"
        val pane = "$parent/A/B"
        val removed = Entry("$parent/A", "A", dir = true, root = parent)
        assertFalse(directoryNeedsRefresh(pane, setOf(File(parent))))
        assertTrue(directoryNeedsRefresh(pane, setOf(File(pane))))
        assertTrue(directoryNeedsRefresh(pane, setOf(File(parent)), removed))
        assertFalse(directoryNeedsRefresh("$parent/AB", setOf(File(parent)), removed))
        assertFalse(directoryNeedsRefresh(pane, setOf(File(parent)), removed.copy(dir = false)))
    }

    @Test fun anEqualLookingReplacementMustBeTestedByFileIdentityNotReference() {
        val reloaded = file.copy()
        val newOccupant = file.copy(identity = "5:18")
        assertTrue(file == reloaded)
        assertTrue(file !== reloaded)
        assertTrue(file.sameActionTarget(reloaded))
        assertFalse(file.sameActionTarget(newOccupant))
        assertTrue(listOf(file).conflictWith(listOf(reloaded, newOccupant)) == newOccupant)
        assertTrue(listOf(file).conflictWith(emptyList()) == null)
    }

    @Test fun aRemovedDirectoryFencesDescendantsButNotAnAdjacentName() {
        val fences = setOf("/synthetic/F", "/synthetic/other.txt")
        assertTrue(fencedPath("/synthetic/F/nested/child.txt", fences))
        assertTrue(fencedPath("/synthetic/F", fences))
        assertTrue(fencedPath("/synthetic/other.txt", fences))
        assertFalse(fencedPath("/synthetic/FF/child.txt", fences))
        assertFalse(fencedPath("/synthetic", fences))
    }

    @Test fun aTrashReceiptCannotRemoveAnOrdinaryFileOrAnotherReceiptVersion() {
        val receipt = Entry("receipt-1", file.name, identity = "receipt-1",
            evidence = file.path, seen = 12, size = file.size)
        assertTrue(receipt.matchesCommittedRemoval(receipt, true))
        assertFalse(receipt.copy(seen = 13).matchesCommittedRemoval(receipt, true))
        assertFalse(receipt.copy(evidence = "/synthetic/other.txt").matchesCommittedRemoval(receipt, true))
        assertFalse(receipt.matchesCommittedRemoval(receipt, false))
        assertFalse(file.matchesCommittedRemoval(receipt, false))
    }
}
