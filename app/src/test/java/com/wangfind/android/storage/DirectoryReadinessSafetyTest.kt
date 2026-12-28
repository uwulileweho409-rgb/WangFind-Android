package com.wangfind.android.storage

import android.app.Application
import android.content.ContentResolver
import android.content.Context
import android.database.MatrixCursor
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.index.FileIndex
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CancellationException
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** The writer may have created descendants before the first scan has indexed anything. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class DirectoryReadinessSafetyTest {
    @get:Rule val temp = TemporaryFolder()
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val database = "tree-${UUID.randomUUID()}.db"
    private val index by lazy { FileIndex(context, database) }
    private val root by lazy { temp.newFolder("volume").canonicalFile }
    private val selected by lazy { Files.createDirectory(root.toPath().resolve("资料")).toFile() }
    private val roots by lazy { listOf(Volume(root, "Synthetic", "external_primary")) }

    @After fun close() {
        index.close()
        context.deleteDatabase(database)
    }

    private fun child(name: String) = File(selected, name).apply {
        Files.createDirectories(requireNotNull(parentFile).toPath())
        writeText("synthetic")
    }

    @Test fun unindexedTemporaryFileInsideAHiddenSubdirectoryVetoesTheTree() {
        val temporary = child(".hidden/cache/附件.pdf.CRDOWNLOAD")
        val gate = FileReadiness(index) { _, _, _, _ -> null }
        assertFalse(index.hasWaitingChild(selected.path))
        assertThrows(StaleEntry::class.java) { gate.requireTreeReady(selected, roots) }
        assertEquals("synthetic", temporary.readText())
    }

    @Test fun aFormalNameBlockedOnlyByMediaStoreIsCheckedAgainAfterRelease() {
        val pdf = child("内层/成绩单.pdf")
        var pending = 1
        var trashed = 0
        val gate = FileReadiness(index) { _, columns, args, _ ->
            assertEquals(MediaStore.MATCH_INCLUDE, args.getInt(MediaStore.QUERY_ARG_MATCH_PENDING))
            assertEquals(MediaStore.MATCH_INCLUDE, args.getInt(MediaStore.QUERY_ARG_MATCH_TRASHED))
            assertEquals(listOf(pdf.path), args.getStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS)?.toList())
            MatrixCursor(columns).apply { addRow(arrayOf(pdf.path, pending, trashed)) }
        }
        assertFalse(index.hasWaitingChild(selected.path))
        assertThrows(StaleEntry::class.java) { gate.requireTreeReady(selected, roots) }
        pending = 0
        trashed = 1
        assertThrows(StaleEntry::class.java) { gate.requireTreeReady(selected, roots) }
        trashed = 0
        gate.requireTreeReady(selected, roots)
        assertEquals("synthetic", pdf.readText())
    }

    @Test fun allBatchesAndTheLastPartialBatchAreCheckedWithoutReadingASibling() {
        val paths = List(197) { child("组-${it % 3}/文稿-$it.pdf").path }.toSet()
        val unrelated = Files.createDirectories(root.toPath().resolve("资料-old"))
        Files.write(unrelated.resolve("留存.part"), byteArrayOf(1))
        val visited = mutableSetOf<String>()
        val gate = FileReadiness(index) { _, columns, args, _ ->
            val batch = requireNotNull(args.getStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS))
            assertTrue(batch.size in 1..96)
            assertTrue(batch.all { it in paths })
            visited.addAll(batch)
            MatrixCursor(columns).apply {
                if (visited == paths) addRow(arrayOf(batch.last(), 1, 0))
            }
        }
        assertThrows(StaleEntry::class.java) { gate.requireTreeReady(selected, roots) }
        assertEquals(paths, visited)
    }

    @Test fun symlinkStopsTraversalWithoutLookingUpAnExternalPath() {
        val outside = temp.newFolder("outside").canonicalFile
        val keep = File(outside, "private.txt").apply { writeText("unchanged") }
        Files.createSymbolicLink(selected.toPath().resolve("alias"), outside.toPath())
        val gate = FileReadiness(index) { _, _, _, _ -> throw AssertionError("followed a directory link") }
        val error = runCatching { gate.requireTreeReady(selected, roots) }.exceptionOrNull()
        assertTrue(error is IOException || error is SecurityException)
        assertEquals("unchanged", keep.readText())
    }

    @Test fun cancellationDuringEnumerationStopsBeforeTheNextQuery() {
        repeat(197) { child("document-$it.pdf") }
        var calls = 0
        val gate = FileReadiness(index) { _, columns, _, _ ->
            calls++
            MatrixCursor(columns)
        }
        assertThrows(CancellationException::class.java) {
            gate.requireTreeReady(selected, roots) { calls > 0 }
        }
        assertEquals(1, calls)
    }
}
