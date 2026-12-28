package com.wangfind.android.storage

import android.app.Application
import android.content.Context
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.OperationCanceledException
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

/** No real filesystem reads. The provider and checked object identities are synthetic. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class RetainedMediaTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val database = "retained-${UUID.randomUUID()}.db"
    private val volume = Volume(File("/synthetic"), "测试", "external_primary")
    private val roots = listOf(volume)
    private val source = File(volume.dir, "initial/doc.pdf")
    private val moved = File(volume.dir, "excluded/doc.pdf")
    private val copy = File(volume.dir, "elsewhere/doc.pdf")
    private val row = Entry(source.path, source.name, root = volume.root, size = 52, modified = 1300,
        identity = "1:401", seen = 1400)
    private val columns = arrayOf("_data", "is_pending", "is_trashed")
    private lateinit var index: FileIndex

    @Before fun open() = runBlocking {
        index = FileIndex(context, database)
        index.setRoots(setOf(volume.root))
        update(LifecycleEvidence(true, true))
        index.forget(row.path)
        index.setRoots(emptySet()) // Cold DocumentProvider. Only its own current grants are available.
    }

    private suspend fun update(flags: LifecycleEvidence) {
        val scan = index.begin(volume.root, full = true)
        index.upsertObserved(scan, listOf(row), mapOf(row.path to flags))
        index.finish(scan, true)
    }

    @After fun close() {
        index.close()
        context.deleteDatabase(database)
    }

    private fun gate(query: MediaQuery) = FileReadiness(index, {
        Facts(false, row.size, row.modified, if (it == moved) row.identity else "1:402")
    }, query)

    @Test fun missingProviderCannotReleaseAMatchingMovedObjectOrBlockCopies() {
        val gate = gate { _, _, _, _ -> throw SecurityException("synthetic provider denied") }
        assertEquals(setOf(moved.path), gate.blocked(listOf(moved, copy), roots))
        assertThrows(StaleEntry::class.java) { gate.requireReady(moved, roots) }
        gate.requireReady(copy, roots)
        assertEquals(setOf(moved.path), gate.blocked(listOf(moved), emptyList()))
    }

    @Test fun requireExplicitReleaseOnOneExactRowAndForEveryHeldColumn() {
        for (response in listOf(
            MatrixCursor(arrayOf("_data", "is_pending")).apply { addRow(arrayOf(moved.path, 0)) },
            MatrixCursor(columns).apply { addRow(arrayOf(moved.path, 0, null)) },
            MatrixCursor(columns).apply { addRow(arrayOf(moved.path, null, 0)) },
            MatrixCursor(columns).apply { addRow(arrayOf(moved.path.uppercase(), 0, 0)) },
            MatrixCursor(columns).apply { addRow(arrayOf(copy.path, 0, 0)) },
            MatrixCursor(columns).apply { repeat(2) { addRow(arrayOf(moved.path, 0, 0)) } },
            MatrixCursor(columns).apply {
                addRow(arrayOf(moved.path, 0, 0))
                addRow(arrayOf(moved.path, 1, 0))
            },
            MatrixCursor(columns).apply {
                addRow(arrayOf(moved.path, 0, 0))
                repeat(21) { addRow(arrayOf(copy.path, 0, 0)) }
            }
        )) {
            val guard = gate { _, _, _, _ -> response }
            assertThrows(StaleEntry::class.java) { guard.requireReady(moved, roots) }
        }
        gate { _, _, _, _ ->
            MatrixCursor(columns).apply { addRow(arrayOf(moved.path, 0, 0)) }
        }.requireReady(moved, roots)
        // A read check does not rewrite the scanner's state or grant future access.
        assertEquals(setOf(moved.path), gate { _, _, _, _ -> null }.blocked(listOf(moved), roots))
    }

    @Test fun cancellationStopsTheVetoReadWithoutQueryingTheProvider() {
        val signal = CancellationSignal()
        val guard = FileReadiness(index, {
            signal.cancel()
            Facts(false, row.size, row.modified, row.identity)
        }) { _, _, _, _ -> error("must not contact provider") }
        assertThrows(OperationCanceledException::class.java) { guard.blocked(listOf(moved), roots, signal) }
    }

    @Test fun currentIndexReleaseAlsoStopsExtraIdentityReads() = runBlocking<Unit> {
        index.setRoots(setOf(volume.root))
        update(LifecycleEvidence(false, false))
        val guard = FileReadiness(index, { error("no outstanding media evidence") }) { _, _, _, _ -> null }
        guard.requireReady(moved, roots)
    }
}
