package com.wangfind.android.storage

import com.wangfind.android.model.Entry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StabilityOverflowTest {
    private var wall = 1_780_000_000_000L
    private val facts = Facts(directory = false, bytes = 0, modified = 125, identity = "1:2")

    private fun previous(path: String, attrs: Facts = facts) = Entry(
        path, path.substringAfterLast('/'), modified = attrs.modified, size = attrs.bytes,
        identity = attrs.identity, confirmed = wall, pending = true
    )

    private fun Stability.retry(
        path: String, elapsed: Long, old: Entry?, attrs: Facts = facts
    ) = waitFor(path, attrs, old, explicitPending = false, baseline = false, closed = false, now = elapsed)

    @Test fun tenThousandNewFilesSettleOnSecondScanInIdenticalOrder() {
        val gate = Stability(wallClock = { wall })
        val rows = List(10_000) { index ->
            val path = "/volume/Download/批量-" + index + ".pdf"
            val attrs = facts.copy(identity = "7:" + index, bytes = index.toLong())
            assertTrue(gate.retry(path, 0, null, attrs))
            previous(path, attrs) to attrs
        }
        wall += 1450
        assertEquals(0, rows.count { (row, attrs) -> gate.retry(row.path, 1450, row, attrs) })
    }

    @Test fun metadataChangesAndFutureRowsNeverCountAsASecondObservation() {
        val path = "/volume/Download/out.pdf"
        val old = previous(path)
        val cases = listOf(
            old.copy(path = "/another"),
            old.copy(size = 4),
            old.copy(modified = 9999),
            old.copy(identity = "1:3"),
            old.copy(dir = true),
            old.copy(confirmed = old.confirmed + 60_000),
            old.copy(confirmed = 0),
            null
        )
        val gate = Stability(capacity = 1, wallClock = { wall })
        assertTrue(gate.retry(path, 0, null))
        assertTrue(gate.retry("/other", 0, null))
        wall += 1450
        for (bad in cases) {
            assertTrue(gate.retry(path, 1450, bad))
            assertTrue(gate.retry("/other", 1450, null))
        }
        assertFalse(gate.retry(path, 1450, old))
    }

    @Test fun processRestartAndWallClockJumpsRequireAFreshStableWindow() {
        val path = "/volume/Download/out.bin"
        for (jump in listOf(-3_600_000L, 3_600_000L)) {
            val gate = Stability(capacity = 1, wallClock = { wall })
            val stale = previous(path)
            assertTrue(gate.retry(path, 5, null))
            assertTrue(gate.retry("/other", 5, null))
            wall += 1450 + jump
            assertTrue(gate.retry(path, 1455, stale))
            assertTrue(gate.retry("/other", 1455, null))
            val current = previous(path)
            wall += 1450
            val restarted = Stability(capacity = 1, wallClock = { wall })
            assertTrue(restarted.retry(path, 2905, current))
            assertFalse(gate.retry(path, 2905, current))
        }
    }

    @Test fun rapidRepeatedObservationsCannotUseFirstDiscoveryTime() {
        val gate = Stability(capacity = 1, wallClock = { wall })
        val path = "/volume/Download/movie.mp4"
        var prior: Entry? = null
        for (tick in 0..4200 step 700) {
            assertTrue(gate.retry(path, tick.toLong(), prior))
            assertTrue(gate.retry("/new-" + tick, tick.toLong(), null))
            prior = previous(path)
            wall += 700
        }
        wall += 750
        assertFalse(gate.retry(path, 5650, prior))
    }

    @Test fun clockRollbackAndBrokenIdentityCannotOverrideCurrentSnapshot() {
        val gate = Stability(capacity = 1, wallClock = { wall })
        val p = "/volume/Download/a.bin"
        assertTrue(gate.retry(p, 100, null))
        assertTrue(gate.retry(p, 90, null))
        assertTrue(gate.retry(p, 2000, null, facts.copy(identity = "")))
        assertTrue(gate.retry(p, 3350, null))
        assertFalse(gate.retry(p, 4700, null))
    }

    @Test fun pendingAndTemporaryEntriesRemainHiddenEvenAfterCloseAndOverflow() {
        val gate = Stability(capacity = 1, wallClock = { wall })
        val names = listOf("a.part" to null, "b.pdf" to MediaHint(pending = true),
            "c.txt" to MediaHint(trashed = true))
        val old = names.map { (name, _) ->
            val p = "/volume/Download/" + name
            assertTrue(gate.retry(p, 0, null))
            previous(p)
        }
        wall += 1450
        for ((row, pair) in old.zip(names)) {
            val hint = pair.second
            val explicit = FileFacts.temporary(row.name) || hint?.pending == true || hint?.trashed == true
            val retry = gate.waitFor(row.path, facts, row, explicit, false, true, 1450)
            assertFalse(retry)
            val indexed = FileFacts.entry(File(row.path), "/volume", false, facts.bytes, facts.modified,
                facts.identity, wall, hint, row, retry)
            assertTrue(indexed.pending)
        }
    }
}
