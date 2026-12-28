package com.wangfind.android.index

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Sort
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class InboxOrderTest {
    private val root = "/synthetic/main"
    private val revoked = "/synthetic/other"
    private val firstScan = 1_700_000_000_000L
    private val observed = firstScan + 86_400_000L

    private fun row(name: String, modified: Long, added: Long = 0L) = Entry(
        path = "$root/$name", name = name, modified = modified, size = 4096, mime = "application/pdf",
        ext = "pdf", kind = "文档", source = "下载", added = added, seen = firstScan, root = root
    )

    private fun checkIndex(block: suspend FileIndex.() -> Unit) = runBlocking<Unit> {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val db = "home-order-${UUID.randomUUID()}.db"
        try {
            FileIndex(app, db).use { index ->
                index.setRoots(setOf(root))
                index.block()
            }
        } finally {
            app.deleteDatabase(db)
        }
    }

    private suspend fun FileIndex.load(rows: List<Entry>, baseline: Boolean, volume: String = root) {
        val batch = begin(volume, baseline)
        upsert(batch, rows)
        finish(batch, true)
    }

    private fun oneArrival(future: Boolean) = checkIndex {
        val old = (1..72).map {
            if (future) row("archive-$it.pdf", observed + 365L * 86_400_000)
            else row("archive-$it.pdf", 31, firstScan - 1000)
        }
        load(old, true)
        assertTrue(isReady(root))
        val arrival = row("incoming-old.pdf", 7, if (future) 0 else 90_000).copy(seen = observed)
        load(listOf(arrival), false)
        val stored = checkNotNull(get(arrival.path))
        assertFalse(stored.baseline)
        assertEquals(if (future) observed else 90_000L, stored.eventTime)
        assertEquals(7L, stored.modified)
        val ordinary = search("", Sort.NEWEST, 73)
        assertEquals(arrival.path, ordinary.last().path)
        assertTrue(ordinary.take(72).all { it.baseline })
        val slice = search("", Sort.NEWEST, 73, inbox = true)
        assertEquals(73, slice.size)
        // MainModel keeps 72 rows and uses the last row to decide whether to load more.
        assertEquals(arrival.path, slice.first().path)
        assertEquals(ordinary.dropLast(1), slice.drop(1))
        assertEquals(slice.drop(72), search("", Sort.NEWEST, 73, 72, inbox = true))
        assertEquals(stored, get(arrival.path))
        assertEquals(ordinary, search("", Sort.NEWEST, 73))
    }

    @Test fun futureFilesystemDatesCannotDisplaceANewlySeenPdf() = oneArrival(future = true)

    @Test fun existingMediaDatesCannotDisplaceANewPdfWithAnOldAddedTime() = oneArrival(future = false)

    @Test fun defaultHomeOrdersBeforePaginationAndKeepsAllVisibilityChecks() = checkIndex {
        load((1..95).map { row("historical-$it.pdf", observed + it % 4) }, true)
        val fresh = (1..81).map { row("incoming-$it.pdf", 10, 20L + it % 4).copy(seen = observed) }
        val hidden = row("hidden.pdf", 99).copy(hidden = true)
        val pending = row("pending.pdf", 100).copy(pending = true)
        val dir = row("folder", 102).copy(dir = true)
        val tone = row("tone.ogg", 103).copy(
            path = "$root/Android/media/com.example/Notifications/tone.ogg", kind = "音频", ext = "ogg")
        load(fresh + listOf(hidden, pending, dir, tone), false)
        setRoots(setOf(root, revoked))
        load(emptyList(), true, revoked)
        load(listOf(row("not-granted.pdf", 104).copy(root = revoked, path = "$revoked/not-granted.pdf")), false, revoked)
        setRoots(setOf(root))
        val all = lookup(fresh.map { it.path } + (1..95).map { "$root/historical-$it.pdf" }).values
        assertEquals(176, all.size)
        val expected = all.sortedWith(compareBy<Entry> { it.baseline }.thenByDescending { it.eventTime }
            .thenByDescending { it.id })
        val pages = (0..3).flatMap { offset ->
            search("", Sort.NEWEST, 73, offset * 72, inbox = true, showHidden = true).take(72)
        }
        assertEquals(expected.map { it.id }, pages.map { it.id })
        assertEquals(expected.take(73), search("", Sort.NEWEST, 73, -1, inbox = true))
        assertTrue(search("", Sort.NEWEST, 73, Int.MAX_VALUE, inbox = true).isEmpty())
        assertTrue(search("is:pending", Sort.NEWEST, 73, inbox = true).isEmpty())
        setRoots(emptySet())
        assertTrue(search("", Sort.NEWEST, 73, inbox = true).isEmpty())
    }

    @Test fun explicitFiltersQueriesAndOtherSortsRetainTheirOwnOrder() = checkIndex {
        load(listOf(row("archive.pdf", observed + 100)), true)
        load(listOf(row("new.pdf", 10, 500).copy(seen = observed)), false)
        val chronological = search("", Sort.NEWEST, 72)
        assertEquals(listOf("archive.pdf", "new.pdf"), chronological.map { it.name })
        assertEquals(chronological, search("pdf", Sort.NEWEST, 72, inbox = true))
        assertEquals(chronological, search("", Sort.NEWEST, 72, inbox = true, from = 1))
        assertEquals(chronological, search("", Sort.NEWEST, 72, inbox = true, until = observed + 101))
        assertEquals(chronological, search("", Sort.NEWEST, 72, inbox = true, kind = "文档"))
        assertEquals(chronological, search("", Sort.NEWEST, 72, inbox = true, source = "下载"))
        for (sort in Sort.entries.filter { it != Sort.NEWEST }) {
            assertEquals(search("", sort, 72), search("", sort, 72, inbox = true))
        }
    }
}
