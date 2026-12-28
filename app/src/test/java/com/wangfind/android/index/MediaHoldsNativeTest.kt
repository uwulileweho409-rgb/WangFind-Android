package com.wangfind.android.index

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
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

/** Native SQLite over synthetic object identities only. No shared-storage access. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class MediaHoldsNativeTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val name = "hold-${UUID.randomUUID()}.db"
    private val root = "/synthetic/private-root"
    private val other = "$root-2"
    private val writing = LifecycleEvidence(true, false)
    private val published = LifecycleEvidence(false, false)
    private lateinit var index: FileIndex

    private fun file(path: String, key: String = "1:301", volume: String = root) = Entry(
        "$volume/$path", path.substringAfterLast('/'), root = volume, identity = key, size = 35,
        modified = 7123, seen = 8111, added = 7999, confirmed = 8112, ext = "pdf"
    )

    private fun <T> db(block: (SQLiteDatabase) -> T): T = IndexDatabase(context, name).use {
        block(it.writableDatabase)
    }

    private fun count() = db {
        it.compileStatement("SELECT COUNT(*) FROM media_holds").use { q -> q.simpleQueryForLong() }
    }

    private suspend fun observe(row: Entry, evidence: LifecycleEvidence? = null): Entry {
        val batch = index.begin(row.root, true)
        val flags = if (evidence == null) emptyMap() else mapOf(row.path to evidence)
        index.upsertObserved(batch, listOf(row), flags)
        index.finish(batch, true)
        return checkNotNull(index.get(row.path))
    }

    private suspend fun excludeChildren(parent: String) {
        val batch = index.begin(root, false)
        assertTrue(index.reconcileDirectory(batch, parent))
        index.finish(batch, true)
    }

    @Before fun open() = runBlocking {
        index = FileIndex(context, name)
        index.setRoots(setOf(root, other))
    }

    @After fun close() {
        index.close()
        context.deleteDatabase(name)
    }

    @Test fun droppedDirectorySurvivesRestartRevocationAndRebuildUntilBothFlagsClear() = runBlocking<Unit> {
        val parent = file("skip", "1:300").copy(dir = true, size = 0)
        val child = file("skip/private-name.pdf")
        observe(parent)
        observe(child, LifecycleEvidence(true, true))
        excludeChildren(root)
        assertNull(index.get(child.path))
        assertTrue(index.search("private-name", Sort.NAME, 10, showHidden = true).isEmpty())
        assertEquals(1L, count())
        db { sql ->
            sql.rawQuery("SELECT * FROM media_holds", null).use { c ->
                assertTrue(c.moveToFirst())
                val fields = c.columnNames.toSet()
                assertEquals(setOf("seq", "volume_key", "object_key", "size", "modified", "pending",
                    "baseline", "seen", "added", "event_time"), fields)
                for (i in c.columnNames.indices) {
                    val value = c.getString(i)
                    assertFalse(value.contains('/') || value.contains(child.name) || value == child.identity)
                }
            }
        }
        index.close()
        open()
        index.setRoots(setOf(other))
        assertNull(index.get(child.path))
        assertFalse(observe(file("skip/private-name.pdf", volume = other)).pending)
        index.setRoots(setOf(root))
        val moved = file("another/renamed.pdf")
        val restored = observe(moved)
        assertTrue(restored.pending && restored.hidden)
        assertTrue(index.search("is:pending", Sort.NAME, 10, showHidden = true).isEmpty())
        val trashOnly = observe(moved, LifecycleEvidence(false, null))
        assertTrue(trashOnly.pending && trashOnly.hidden)
        index.reset(root)
        assertTrue(observe(moved).pending)
        assertFalse(observe(moved, LifecycleEvidence(null, false)).pending)
        assertEquals(0L, count())
        index.reset(root)
        assertFalse(observe(moved).pending)
    }

    @Test fun expiredMoveHintStillProtectsTheOriginalObjectButNotItsSameNameCopy() = runBlocking<Unit> {
        val original = file("prior.pdf")
        observe(original, writing)
        excludeChildren(root)
        db { it.execSQL("UPDATE recent_moves SET expires=0") }
        val copy = original.copy(identity = "1:302")
        assertFalse(observe(copy).pending)
        val moved = file("renamed.pdf").copy(seen = 13000, added = 0)
        val held = observe(moved, LifecycleEvidence(null, false))
        assertTrue(held.pending)
        assertEquals(original.seen, held.seen)
        assertEquals(listOf(copy.path), index.search("", Sort.NAME, 5, inbox = true).map { it.path })
        assertFalse(observe(moved, published).pending)
        assertEquals(0L, count())
        assertEquals(2, index.search("", Sort.NAME, 5, inbox = true).size)
    }

    @Test fun aReusedInodeWithDifferentFingerprintCannotInheritDetachedEvidence() = runBlocking<Unit> {
        val sample = file("prior.pdf")
        val inputs = listOf(sample.copy(size = 900), sample.copy(modified = 900), sample.copy(added = 900))
        for (replacement in inputs) {
            observe(sample, writing)
            excludeChildren(root)
            // Even an unexpired pending move hint must not override the changed fingerprint.
            assertFalse(observe(replacement).pending)
            assertEquals(0L, count())
            index.reset(root)
        }
        val ambiguous = sample.copy(identity = "")
        assertTrue(observe(ambiguous, writing).pending)
        assertEquals(0L, count())
        excludeChildren(root)
        assertFalse(observe(ambiguous).pending)
        observe(sample.copy(pending = true))
        assertEquals(0L, count())
    }

    @Test fun upgradeFromV3ImportsPositiveEvidenceAndSkipsSupersededMoves() = runBlocking<Unit> {
        index.close()
        val schema = IndexDatabase(context, name)
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
            listOf("schema-1", "schema-2", "schema-3").forEach { schema.install(db, it) }
            db.execSQL("INSERT INTO volumes(root,ready) VALUES(?,1)", arrayOf(root))
            for ((key, mode) in listOf("1:301" to 5, "1:302" to 0)) {
                db.execSQL("""INSERT INTO files(path,parent,root,name,dir,size,modified,mime,ext,kind,
                    source,evidence,confidence,added,seen,confirmed,identity,hidden,pending,
                    baseline,event_time,search_key,stamp) VALUES(?,?,?, ?,0,35,7123,'','pdf',
                    '文档','未知','',0,7999,8111,8112,?,0,?,1,7999,'',1)""",
                    arrayOf("$root/$key.pdf", root, root, "$key.pdf", key, mode))
            }
            for (id in 302..303) {
                db.execSQL("""INSERT INTO recent_moves(root,identity,old_id,size,modified,dir,pending,
                    seen,added,baseline,expires,baseline_time) VALUES(?,?,?,35,7123,0,11,8111,7999,1,0,7999)""",
                    arrayOf(root, "1:$id", id))
            }
            db.version = 3
        }
        schema.close()
        open()
        assertEquals(2L, count())
        assertTrue(index.isReady(root))
        index.reset(root)
        assertTrue(observe(file("old.pdf")).pending)
        assertFalse(observe(file("already-cleared.pdf", "1:302")).pending)
        assertTrue(observe(file("trash.pdf", "1:303")).hidden)
    }

    @Test fun onlyKnownMediaStatesCanOccupyTheBoundedAwaitingQueue() = runBlocking<Unit> {
        val states = listOf(0, 1, 3, 5, 7, 9, 11, 13, 15, 17, 19, 21, 255)
        val rows = states.map { file("state-$it/doc.pdf", "2:${it + 1}") }
        val scan = index.begin(root, true)
        index.upsert(scan, rows)
        index.finish(scan, true)
        db { sql ->
            for ((row, code) in rows.zip(states)) {
                sql.execSQL("UPDATE files SET pending=? WHERE path=?", arrayOf(code, row.path))
            }
            sql.rawQuery("EXPLAIN QUERY PLAN SELECT parent FROM files WHERE root=? AND pending>=4 " +
                "AND ${MediaHolds.CONFIRMED} GROUP BY parent ORDER BY MIN(confirmed),parent LIMIT 32",
                arrayOf(root)).use { c ->
                val plan = buildList { while (c.moveToNext()) add(c.getString(3)) }
                assertTrue(plan.joinToString(), plan.any { "by_media_pending" in it })
            }
        }
        val expected = listOf(5, 7, 9, 11, 13, 15).map { "$root/state-$it" }.toSet()
        assertEquals(expected, index.awaitingMedia(root).toSet())
        assertEquals(0L, count())
    }

    @Test fun failedPublicationRollsBackTheReleaseAndTheHistoryIsBounded() = runBlocking<Unit> {
        val row = file("prior.pdf")
        observe(row, writing)
        db { it.execSQL("CREATE TRIGGER fail_update BEFORE UPDATE ON files BEGIN SELECT RAISE(ABORT,'test'); END") }
        assertTrue(runCatching { observe(row, published) }.exceptionOrNull() is SQLiteException)
        assertEquals(1L, count())
        db { sql ->
            sql.execSQL("DROP TRIGGER fail_update")
            sql.execSQL("""WITH RECURSIVE n(i) AS (SELECT 0 UNION ALL SELECT i+1 FROM n WHERE i<99)
                INSERT INTO media_holds(volume_key,object_key,size,modified,pending,baseline,seen,added,event_time)
                SELECT 'scope',a.i*100+b.i,1,1,5,0,1,1,1 FROM n a,n b LIMIT 8193""")
        }
        assertEquals(8192L, count())
        assertTrue(observe(row).pending)
    }
}
