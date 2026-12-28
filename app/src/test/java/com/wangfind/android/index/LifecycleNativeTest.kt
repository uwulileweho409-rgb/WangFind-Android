package com.wangfind.android.index

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Sort
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** Real SQLite transactions, isolated synthetic volume. No access to shared storage. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class LifecycleNativeTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val name = "lifecycle-${UUID.randomUUID()}.db"
    private lateinit var volume: File
    private val root get() = volume.path
    private lateinit var index: FileIndex
    private val published = LifecycleEvidence(false, false)

    @Before fun prepare() = runBlocking {
        volume = Files.createTempDirectory(context.cacheDir.toPath(), "lifecycle-").toFile()
        open()
    }

    private suspend fun open() {
        index = FileIndex(context, name)
        index.setRoots(setOf(root))
    }

    @After fun clean() {
        if (::index.isInitialized) index.close()
        context.deleteDatabase(name)
        if (::volume.isInitialized && volume.parentFile == context.cacheDir &&
            volume.name.startsWith("lifecycle-")
        ) check(volume.delete())
    }

    private fun file(relative: String, key: String = "1:101") = Entry(
        "$root/$relative", relative.substringAfterLast('/'), size = 51, modified = 12,
        identity = key, seen = 5000, confirmed = 6000, root = root, ext = "pdf"
    )

    private suspend fun observe(row: Entry, status: LifecycleEvidence? = null): Entry {
        val batch = index.begin(root, full = true)
        val flags = if (status == null) emptyMap() else mapOf(row.path to status)
        index.upsertObserved(batch, listOf(row), flags)
        index.finish(batch, true)
        return checkNotNull(index.get(row.path))
    }

    @Test fun positiveLifecycleEvidenceSurvivesRestartMissingRowsAndOmittedColumns() = runBlocking<Unit> {
        val row = file("收件箱.pdf")
        val first = observe(row.copy(pending = true), LifecycleEvidence(true, false))
        assertTrue(first.pending && first.baseline)
        index.close()
        open()
        assertEquals(listOf(root), index.awaitingMedia(root))
        assertTrue(observe(row).pending)
        assertTrue(observe(row, LifecycleEvidence(null, false)).pending)
        assertTrue(index.search("", Sort.NEWEST, 10, inbox = true).isEmpty())
        index.setRoots(emptySet())
        assertTrue(index.awaitingMedia(root).isEmpty())
        index.setRoots(setOf(root))
        val finished = observe(row.copy(seen = 9000), published)
        assertFalse(finished.pending)
        assertFalse(finished.baseline)
        assertEquals(first.seen, finished.eventTime)
        assertTrue(index.awaitingMedia(root).isEmpty())
        assertEquals(finished, index.search("", Sort.NEWEST, 10, inbox = true).single())
    }

    @Test fun systemTrashRequiresExplicitReleaseAndPreservesHistoricalDate() = runBlocking<Unit> {
        val row = file("回收与恢复.pdf")
        val first = observe(row.copy(hidden = true, pending = true), LifecycleEvidence(false, true))
        assertTrue(first.pending && first.hidden)
        assertTrue(observe(row, LifecycleEvidence(false, null)).hidden)
        assertTrue(observe(row).pending)
        assertTrue(index.search("", Sort.NEWEST, 10, showHidden = true).isEmpty())
        val restored = observe(row, published)
        assertTrue(restored.baseline)
        assertFalse(restored.hidden || restored.pending)
        assertEquals(first.id, restored.id)
        assertEquals(row.modified, restored.eventTime)
    }

    @Test fun inPlaceEditAndDelayedMediaRegistrationDoNotChangeAcquisitionTime() = runBlocking<Unit> {
        val row = file("论文.pdf")
        val first = observe(row)
        val edit = row.copy(size = 512, modified = 90_000, seen = 90_000, added = 90_000)
        assertTrue(observe(edit.copy(pending = true)).pending)
        val updated = observe(edit)
        assertEquals(first.id, updated.id)
        assertTrue(updated.baseline)
        assertEquals(first.seen, updated.seen)
        assertEquals(edit.modified, updated.modified)
        assertEquals(edit.added, updated.added)
        assertEquals(first.eventTime, updated.eventTime)
        assertEquals(first.eventTime, updated.baselineTime ?: -1L)
        assertTrue(index.search("", Sort.NEWEST, 10, inbox = true, from = 50_000).isEmpty())
        val copied = observe(edit.copy(path = "$root/副本.pdf", name = "副本.pdf", identity = "1:102"))
        assertNotEquals(updated.id, copied.id)
        assertFalse(copied.baseline)
        assertEquals(edit.added, copied.eventTime)
    }

    @Test fun anUnpairedMoveAfterAnEditPreservesTheOriginalTimestamp() = runBlocking<Unit> {
        val first = observe(file("老文件.pdf"))
        val edited = observe(file("老文件.pdf").copy(modified = 8000))
        val removal = index.begin(root, full = false)
        assertTrue(index.reconcileDirectory(removal, root))
        index.finish(removal, true)
        assertNull(index.get(first.path))
        val moved = file("改名.pdf").copy(modified = edited.modified, seen = 9000)
        val pending = observe(moved.copy(pending = true))
        assertEquals(edited.id, pending.id)
        val complete = observe(moved)
        assertEquals(first.id, complete.id)
        assertTrue(complete.baseline)
        assertEquals(first.eventTime, complete.eventTime)
    }

    @Test fun anObjectAtTheSamePathDoesNotInheritReplacedLifecycleFlags() = runBlocking<Unit> {
        val row = file("交换.pdf")
        val old = observe(row.copy(pending = true), LifecycleEvidence(true, false))
        val other = observe(row.copy(identity = "1:999", modified = 4444))
        assertNotEquals(old.id, other.id)
        assertFalse(other.pending)
        assertTrue(index.awaitingMedia(root).isEmpty())
    }

    @Test fun observedChildrenWinWhenParentRenameIsDeliveredLast() = runBlocking<Unit> {
        val original = file("原目录", "1:10").copy(dir = true, size = 0, ext = "", kind = "文件夹")
        val before = file("原目录/a.pdf")
        val sibling = file("原目录/b.pdf", "1:102")
        val base = index.begin(root, full = true)
        index.upsert(base, listOf(original, before, sibling))
        index.finish(base, true)
        val oldSibling = checkNotNull(index.get(sibling.path))
        val replacement = file("新目录/a.pdf", "1:500").copy(size = 91)
        val moved = original.copy(path = "$root/新目录", name = "新目录")
        val batch = index.begin(root, full = false)
        index.upsert(batch, listOf(replacement))
        index.upsert(batch, listOf(moved))
        index.finishDirectory(batch, root)
        index.finish(batch, true)
        assertNull(index.get(before.path))
        assertNull(index.get(sibling.path))
        assertEquals(91L, checkNotNull(index.get(replacement.path)).size)
        assertEquals(oldSibling.id, checkNotNull(index.get("$root/新目录/b.pdf")).id)
    }

    @Test fun newDamagedOrResetIndexCannotReuseIndependentDirectoryCheckpoints() = runBlocking<Unit> {
        assertFalse(index.canResume(root))
        val pending = index.begin(root, full = true)
        assertTrue(index.canResume(root))
        index.finish(pending, false)
        assertTrue(index.canResume(root))
        index.close()
        assertTrue(context.deleteDatabase(name))
        context.getDatabasePath(name).writeBytes(ByteArray(8192) { 97 })
        open()
        assertFalse(index.canResume(root))
        observe(file("基线.pdf"))
        assertFalse(index.canResume(root))
        index.reset(root)
        assertFalse(index.canResume(root))
    }

    @Test fun v2MigrationProtectsHistoryAndKeepsOldBooleanPendingRows() = runBlocking<Unit> {
        index.close()
        val row = file("原有.pdf")
        val helper = IndexDatabase(context, name)
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
            helper.install(db, "schema-1")
            helper.install(db, "schema-2")
            db.execSQL("INSERT INTO volumes(root,ready) VALUES (?,1)", arrayOf(root))
            db.execSQL(
                """INSERT INTO files(path,parent,root,name,dir,size,modified,mime,ext,kind,
                    source,evidence,confidence,added,seen,confirmed,identity,hidden,pending,
                    baseline,event_time,search_key,stamp) VALUES(?,?,?, ?,0,51,12,'','pdf',
                    '文档','未知','',0,90000,5000,6000,?,0,0,1,90000,'',1)""",
                arrayOf(row.path, root, root, row.name, row.identity)
            )
            db.execSQL(
                """INSERT INTO files(path,parent,root,name,dir,size,modified,mime,ext,kind,
                    source,evidence,confidence,added,seen,confirmed,identity,hidden,pending,
                    baseline,event_time,search_key,stamp) VALUES(?,?,?,'等待.pdf',0,51,12,'','pdf',
                    '文档','未知','',0,0,5000,6000,'1:999',0,1,1,12,'',1)""",
                arrayOf("$root/等待.pdf", root, root)
            )
            db.version = 2
        }
        helper.close()
        open()
        assertTrue(index.isReady(root))
        val upgraded = checkNotNull(index.get(row.path))
        assertEquals(90_000L, upgraded.added)
        assertEquals(12L, upgraded.eventTime)
        assertEquals(12L, upgraded.baselineTime ?: -1L)
        assertTrue(index.awaitingMedia(root).isEmpty())
        assertTrue(index.search("", Sort.NEWEST, 10, inbox = true, from = 20).isEmpty())
        val finished = observe(file("等待.pdf", "1:999"))
        assertFalse(finished.pending || finished.baseline)
        assertEquals(5000L, finished.eventTime)
        index.close()
        IndexDatabase(context, name).use { migrated ->
            val db = migrated.readableDatabase
            assertEquals(5, db.version)
            db.rawQuery("SELECT id FROM files INDEXED BY by_inbox " +
                "WHERE pending=0 AND hidden=0 AND dir=0 LIMIT 1", null).use {
                assertTrue(it.moveToFirst())
            }
            db.rawQuery("SELECT baseline_time FROM recent_moves LIMIT 1", null).use {
                assertFalse(it.moveToFirst())
            }
        }
        open()
    }
}
