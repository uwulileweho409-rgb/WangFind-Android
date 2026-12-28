package com.wangfind.android.storage

import android.app.Application
import android.content.Context
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.index.FileIndex
import com.wangfind.android.index.LifecycleEvidence
import com.wangfind.android.model.Entry
import java.io.File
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class FileReadinessTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val database = "hold-${UUID.randomUUID()}.db"
    private val volume = Volume(File("/synthetic"), "测试", "external_primary")
    private val folder = File(volume.dir, "Download")
    private val roots = listOf(volume)
    private val pending = File(folder, "原始文件.pdf")
    private val available = File(folder, "published.pdf")
    private val external = File("/synthetic-old/Download/published.pdf")
    private val item = Entry(pending.path, pending.name, size = 32, modified = 1234, identity = "1:4",
        root = volume.root, pending = true, seen = 1234)
    private lateinit var index: FileIndex

    @Before fun open() = runBlocking {
        index = FileIndex(context, database)
        index.setRoots(setOf(volume.root))
        val scan = index.begin(volume.root, full = true)
        index.upsertObserved(scan, listOf(item), mapOf(item.path to LifecycleEvidence(true, false)))
        index.finish(scan, true)
        Unit
    }

    @After fun clean() {
        if (::index.isInitialized) index.close()
        context.deleteDatabase(database)
    }

    @Test fun indexVetoSurvivesAColdProviderStartAndInaccessibleMediaColumns() = runBlocking {
        index.setRoots(emptySet())
        val gate = FileReadiness(index) { _, _, _, _ -> throw SecurityException() }
        assertNull(index.get(pending.path))
        assertEquals(setOf(pending.path, external.path),
            gate.blocked(listOf(available, pending, external), roots))
        assertThrows(StaleEntry::class.java) { gate.requireReady(pending, roots) }
        assertThrows(StaleEntry::class.java) { gate.requireReady(folder, roots, directory = true) }
        gate.requireReady(File(volume.dir, "Down"), roots, directory = true)
        gate.requireReady(File(volume.dir, "Download-old"), roots, directory = true)
    }

    @Test fun includeProviderPendingAndTrashWithoutAcceptingUnrelatedRows() {
        val trash = File(folder, "hidden.pdf")
        val finished = File(folder, "complete.pdf")
        val partial = File(folder, "file.crdownload")
        val gate = FileReadiness(index) { _, columns, options, _ ->
            assertEquals(MediaStore.MATCH_INCLUDE, options.getInt(MediaStore.QUERY_ARG_MATCH_PENDING))
            assertEquals(MediaStore.MATCH_INCLUDE, options.getInt(MediaStore.QUERY_ARG_MATCH_TRASHED))
            MatrixCursor(columns).apply {
                addRow(arrayOf(available.path, 1, 0))
                addRow(arrayOf(trash.path, 0, 1))
                addRow(arrayOf(finished.path, 0, 0))
                addRow(arrayOf(visibleElsewhere, 1, 1))
            }
        }
        val blocked = gate.blocked(listOf(pending, available, partial, trash, finished), roots)
        assertEquals(setOf(pending.path, available.path, trash.path, partial.path), blocked)
        gate.requireReady(finished, roots)
    }

    @Test fun changingSizeNeverReleasesAWaitingObjectInLiveOrSavedViews() {
        val raw = item.copy(size = 33, modified = 9999, pending = false)
        assertTrue(Browser.reconcileLive(raw, item).pending)
        assertEquals(33, Browser.reconcileLive(raw, item).size)
        assertFalse(Browser.reconcileLive(raw, item.copy(identity = "1:5")).pending)
        assertFalse(Browser.reconcileLive(raw, item.copy(pending = false)).pending)
        assertTrue(Browser.reconcileLive(item, item.copy(pending = false)).pending)
    }

    @Test fun cancellationStopsBeforeContactingTheMediaProvider() {
        val gate = FileReadiness(index) { _, _, _, _ -> error("unreachable") }
        val signal = CancellationSignal().apply { cancel() }
        assertThrows(OperationCanceledException::class.java) { gate.blocked(listOf(available), roots, signal) }
    }

    private val visibleElsewhere get() = File(volume.dir, "Other/published.pdf").path
}
