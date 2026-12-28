package com.wangfind.android.storage

import com.wangfind.android.model.Entry
import java.io.File
import java.io.FileNotFoundException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** Synthetic observations around the media/index check. No filesystem access. */
class ReadOnlySelectionTest {
    private val root = "/synthetic"
    private val file = File(root, "Download/论文.pdf")
    private val current = Facts(false, 12, 54_321, "8:21")
    private val chosen = Entry(file.path, file.name, size = current.bytes, modified = current.modified,
        identity = current.identity, root = root)

    @Test fun aSelectedVersionAndTheSameDirectFileProduceTheSameRecord() {
        var confirmed = 0
        for (row in listOf(chosen, chosen.copy(confirmed = 9_999), null)) {
            val record = ReadOnlyDocuments.verifiedFileRecord(file, root, row, current) {
                confirmed++
                current.copy()
            }
            assertEquals(DocumentRegistry.record(file.path, current), record)
        }
        assertEquals(3, confirmed)
    }

    @Test fun aStaleOrIneligibleSelectionCannotBeReboundBeforeTheReadinessCheck() {
        val stale = listOf(
            chosen.copy(identity = "8:20"), chosen.copy(identity = ""),
            chosen.copy(modified = current.modified + 1), chosen.copy(size = current.bytes + 1),
            chosen.copy(path = "/synthetic/Other/论文.pdf"), chosen.copy(name = "另一份.pdf"),
            chosen.copy(root = "/other"), chosen.copy(dir = true),
            chosen.copy(incompatible = true), chosen.copy(pending = true)
        )
        for (row in stale) {
            assertThrows(FileNotFoundException::class.java) {
                ReadOnlyDocuments.verifiedFileRecord(file, root, row, current) {
                    error("An outdated selection must be rejected before querying readiness")
                }
            }
        }
    }

    @Test fun anEqualSizeAndTimeReplacementDuringReadinessCannotReceiveARecord() {
        for (row in listOf(chosen, null)) {
            for (after in listOf(current.copy(identity = "8:22"), current.copy(modified = 0),
                current.copy(bytes = 13), current.copy(directory = true), current.copy(identity = ""), null)) {
                var checks = 0
                assertThrows(FileNotFoundException::class.java) {
                    ReadOnlyDocuments.verifiedFileRecord(file, root, row, current) {
                        checks++
                        after
                    }
                }
                assertEquals(1, checks)
            }
        }
    }

    @Test fun anUnidentifiableObjectDirectoryOrPartialFileCannotReachTheRegistry() {
        for ((path, facts) in listOf(file to current.copy(identity = ""),
            file to current.copy(directory = true), File(root, "new.pdf.part") to current)) {
            assertThrows(FileNotFoundException::class.java) {
                ReadOnlyDocuments.verifiedFileRecord(path, root, null, facts) {
                    error("Ineligible objects must stop before querying readiness")
                }
            }
        }
    }

    @Test fun aReadinessVetoStopsIssuanceEvenWhenTheSelectedVersionMatches() {
        assertThrows(StaleEntry::class.java) {
            ReadOnlyDocuments.verifiedFileRecord(file, root, chosen, current) { throw StaleEntry() }
        }
    }
}
