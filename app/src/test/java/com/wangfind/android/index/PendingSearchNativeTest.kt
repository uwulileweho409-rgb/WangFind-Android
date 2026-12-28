package com.wangfind.android.index

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Sort
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** Real SQLite index and lifecycle flags. No shared-storage files are accessed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class PendingSearchNativeTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val db = "waiting-${UUID.randomUUID()}.db"
    private val root = "/wf-pending/0"
    private val other = "/wf-pending/01"
    private val writing = LifecycleEvidence(true, false)
    private val published = LifecycleEvidence(false, false)
    private lateinit var index: FileIndex

    @Before fun setup() = runBlocking {
        index = FileIndex(context, db)
        index.setRoots(setOf(root, other))
    }

    @After fun clean() {
        if (::index.isInitialized) index.close()
        context.deleteDatabase(db)
    }

    private fun file(relative: String, volume: String = root) = Entry(
        "$volume/$relative", relative.substringAfterLast('/'), size = 512, modified = 700,
        seen = 1000, root = volume, pending = true, ext = "pdf", kind = "文档", mime = "application/pdf"
    )

    private suspend fun store(rows: List<Entry>, evidence: Map<String, LifecycleEvidence> = emptyMap()) {
        for ((volume, batch) in rows.groupBy { it.root }) {
            val scan = index.begin(volume, full = true)
            index.upsertObserved(scan, batch, evidence)
            index.finish(scan, true)
        }
    }

    @Test fun statusIsOptInAndNeverLeaksIntoInboxPickerOrOtherVolumes() = runBlocking<Unit> {
        val ready = file("is:pending.pdf").copy(pending = false)
        val settling = file("Download/毕业设计甲.pdf").copy(source = "微信")
        val media = file("Download/毕业设计乙.pdf").copy(pending = false, size = 4096)
        val card = file("Download/资料.pdf", other)
        store(listOf(ready, settling, media, card), mapOf(media.path to writing))
        assertEquals(listOf(ready.path), index.search("", Sort.NAME, 30).map(Entry::path))
        assertEquals(ready.path, index.search("\"is:pending\"", Sort.NAME, 30).single().path)
        assertTrue(index.search("毕业设计", Sort.NAME, 30, showHidden = true).isEmpty())
        assertTrue(index.search("is:pending", Sort.NAME, 30, inbox = true).isEmpty())
        assertTrue(index.search("is:pending", Sort.NAME, 30, allowPending = false).isEmpty())
        assertEquals(ready.path, index.search("ext:pdf", Sort.NAME, 30, allowPending = false).single().path)
        val waiting = index.search("is:pending", Sort.SIZE, 30)
        assertEquals(setOf(settling.path, media.path, card.path), waiting.map(Entry::path).toSet())
        assertTrue(waiting.all { it.pending && !it.hidden && !it.dir && !it.incompatible })
        assertEquals(media.path, waiting.first().path)
        assertEquals(settling.path,
            index.search("状态：待确认 bysj source:微信 ext:pdf", Sort.NEWEST, 1).single().path)
        assertEquals(media.path, index.search("is:pending 设计 size:>1KB type:doc", Sort.NAME, 1).single().path)
        assertTrue(index.search("is:pending type:folder", Sort.TYPE, 30).isEmpty())
        assertEquals(1L, index.stats().count)
        assertTrue(index.duplicateCandidates(30).isEmpty())
        index.setRoots(setOf(other))
        assertEquals(card.path, index.search("is:pending", Sort.NAME, 30).single().path)
        index.setRoots(emptySet())
        assertTrue(index.search("is:pending", Sort.NAME, 30).isEmpty())
    }

    @Test fun oldFlagsAndWorkingNamesAreRejectedBeforeOffsetAndLimit() = runBlocking<Unit> {
        val temporary = listOf(
            "A.CRDOWNLOAD", "B.part", "C.PARTIAL", "D.download", "E.opdownload", "F.filepart",
            "G.tmp", "H.temp", "I.downloading", "J.td", "K.bc!", "L.aria2", "M.qdownload", "N.cache",
            "O.pending", "P.pdf~", "~\$A.pdf", ".pending-id-A.pdf", ".trashed-id.pdf", ".hidden/A.pdf",
            "Download/Cache/B.pdf", "Download/.wangfind-trash/inner.pdf", "thumbnails/C.pdf"
        ).map { file(it).copy(ext = "", size = 4096) }
        val hidden = file("Hidden.pdf").copy(hidden = true, size = 4096)
        val trash = file("VisibleName.pdf").copy(size = 4096)
        val ok = (1..9).map { file("Download/report-$it.pdf").copy(size = it.toLong()) }
        store(temporary + hidden + trash + ok, mapOf(trash.path to LifecycleEvidence(true, true)))
        // Simulate a legacy inconsistent flag, never a file mutation. The lifecycle bit wins.
        IndexDatabase(context, db).use {
            it.writableDatabase.execSQL("UPDATE files SET hidden=0 WHERE path=?", arrayOf(trash.path))
        }
        assertTrue(requireNotNull(index.get(trash.path)).pending)
        val expected = ok.reversed().map(Entry::path)
        val actual = (0..9 step 3).flatMap { offset ->
            index.search("is:pending", Sort.SIZE, 3, offset, showHidden = true).map(Entry::path)
        }
        assertEquals(expected, actual)
        assertEquals(expected.drop(2).take(2),
            index.search("is:pending report", Sort.SIZE, 2, 2).map(Entry::path))
        assertTrue(index.search("is:pending", Sort.SIZE, 0).isEmpty())
        assertTrue(index.search("is:pending", Sort.SIZE, 3, Int.MAX_VALUE).isEmpty())
        assertEquals(expected.toSet(), index.search("状态:待确认", Sort.TYPE, 100).map(Entry::path).toSet())
    }

    @Test fun explicitPublicationRemovesTheWaitingRowWithoutCreatingDuplicateEvents() = runBlocking<Unit> {
        val row = file("Download/历史文件.pdf").copy(pending = false, identity = "3:543")
        store(listOf(row))
        val original = requireNotNull(index.get(row.path))
        store(listOf(row.copy(pending = true)))
        assertEquals(original.id, index.search("is:pending", Sort.NEWEST, 1).single().id)
        store(listOf(row), mapOf(row.path to writing))
        index.close()
        index = FileIndex(context, db)
        index.setRoots(setOf(root))
        store(listOf(row), mapOf(row.path to LifecycleEvidence(null, false)))
        val held = index.search("is:pending", Sort.NEWEST, 1).single()
        assertTrue(held.pending)
        assertEquals(original.id, held.id)
        assertTrue(index.search("历史文件", Sort.NEWEST, 1).isEmpty())
        store(listOf(row), mapOf(row.path to published))
        assertTrue(index.search("is:pending", Sort.NEWEST, 1).isEmpty())
        val finished = index.search("历史文件", Sort.NEWEST, 1, inbox = true).single()
        assertFalse(finished.pending)
        assertTrue(finished.baseline)
        assertEquals(original.eventTime, finished.eventTime)
        assertEquals(original.id, finished.id)
    }
}
