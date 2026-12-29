package com.wangfind.android.storage

import android.content.ContentResolver
import android.database.MatrixCursor
import android.provider.MediaStore
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class MediaCatalogTest {
    private val volume = Volume(File("/volume"), "合成卷", "external_primary")
    private val download = File(volume.dir, "Download")

    private fun blockedQuery(cancelledRead: suspend (MediaCatalog) -> Unit) = runBlocking {
        val entered = CountDownLatch(1)
        val signalled = CountDownLatch(1)
        val release = CountDownLatch(1)
        val catalog = MediaCatalog { _, _, _, signal ->
            signal.setOnCancelListener {
                signalled.countDown()
                release.countDown()
            }
            entered.countDown()
            // Bounded even on failure. Do not return until the provider sees cancellation.
            release.await(10, TimeUnit.SECONDS)
            signal.throwIfCanceled()
            null
        }
        val job = launch(Dispatchers.IO) { cancelledRead(catalog) }
        try {
            assertTrue("query did not start", entered.await(5, TimeUnit.SECONDS))
            job.cancel()
            assertTrue("cancellation arrived too late", signalled.await(2, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            job.cancelAndJoin()
        }
        assertTrue(job.isCancelled)
    }

    @Test fun directoryCancellationReachesBlockedProvider() = blockedQuery {
        it.directory(volume, download)
    }

    @Test fun changedParentsCancellationReachesBlockedProvider() = blockedQuery {
        it.changedParents(volume, 0)
    }

    @Test fun lifecycleFlagsPrecedeDuplicateRowsAndCursorIsClosed() = runBlocking {
        lateinit var cursor: MatrixCursor
        val catalog = MediaCatalog { _, columns, options, _ ->
            assertEquals(MediaStore.MATCH_INCLUDE, options.getInt(MediaStore.QUERY_ARG_MATCH_PENDING))
            assertEquals(MediaStore.MATCH_INCLUDE, options.getInt(MediaStore.QUERY_ARG_MATCH_TRASHED))
            assertEquals("Download/", options.getStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS)?.single())
            assertTrue(options.getString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER).orEmpty().startsWith("is_pending"))
            MatrixCursor(columns).also {
                cursor = it
                it.addRow(arrayOf<Any?>("a.pdf", 42L, "APPLICATION/PDF", "com.example.test", 1, 0))
                it.addRow(arrayOf<Any?>("a.pdf", 42L, "APPLICATION/PDF", "com.example.test", 0, 0))
                it.addRow(arrayOf<Any?>("b", 0L, null, null, 0, 1))
                it.addRow(arrayOf<Any?>("../invalid", 5L, null, null, 0, 0))
            }
        }
        val rows = catalog.directory(volume, download)
        assertTrue(cursor.isClosed)
        assertEquals(setOf("a.pdf", "b"), rows.keys)
        assertEquals(MediaHint(42_000, "com.example.test", pending = true, mime = "application/pdf"), rows["a.pdf"])
        assertTrue(rows.getValue("b").trashed)
    }

    @Test fun missingOemColumnsFallBackWithoutLosingBasicFacts() = runBlocking {
        var calls = 0
        val catalog = MediaCatalog { _, columns, _, _ ->
            calls++
            if ("owner_package_name" in columns) throw IllegalArgumentException()
            MatrixCursor(columns).apply { addRow(arrayOf<Any?>("a", 123L, "text/plain")) }
        }
        val result = catalog.directory(volume, download)
        assertEquals(3, calls)
        assertEquals(MediaHint(123_000, mime = "text/plain"), result["a"])
    }

    @Test fun changedParentsRejectUnsafePathsButAllowPublicMedia() = runBlocking {
        val catalog = MediaCatalog { _, columns, _, _ ->
            MatrixCursor(columns).apply {
                listOf("Download/", "../outside", "/other", "Android/data/app", "Android/obb",
                    ".wangfind-trash/files", "Pictures/../other", "Download/", "Android/media/app")
                    .forEach { addRow(arrayOf<Any?>(it)) }
            }
        }
        assertEquals(setOf(download, File(volume.dir, "Android/media/app")), catalog.changedParents(volume, 0))
    }

    @Test fun generationPagesFreezeUpperBoundAndResumeByIdWithoutDroppingParents() = runBlocking {
        var calls = 0
        val catalog = MediaCatalog { _, columns, options, _ ->
            calls++
            assertEquals(listOf("_id", "relative_path", "generation_added", "generation_modified"), columns.toList())
            assertEquals("_id ASC", options.getString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER))
            val keys = checkNotNull(options.getStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS))
                .map { it.toLong() }
            assertEquals(10L, keys[1])
            assertEquals(100L, keys[2])
            assertEquals(10L, keys[3])
            assertEquals(100L, keys[4])
            MatrixCursor(columns).apply {
                for (id in (keys[0] + 1L)..100L) addRow(arrayOf<Any?>(id, "Folder$id/", 12L, 12L))
            }
        }
        val start = MediaCursor("v1", 10L, 10L, 0L)
        val first = checkNotNull(catalog.generationChanges(volume, start, MediaGeneration("v1", 100L)))
        assertEquals(96, first.parents.size)
        assertTrue(first.more)
        assertEquals(MediaCursor("v1", 10L, 100L, 96L), first.checkpoint)
        val second = checkNotNull(catalog.generationChanges(volume, first.checkpoint, MediaGeneration("v1", 105L)))
        assertEquals(4, second.parents.size)
        assertTrue(second.more) // changes after the frozen upper bound have their own window
        assertEquals(MediaCursor("v1", 100L, 100L, 0L), second.checkpoint)
        assertEquals(100, (first.parents + second.parents).size)
        assertEquals(2, calls)
    }

    @Test fun generationResetAndMalformedCursorCannotSkipChangedRows() = runBlocking {
        var args: List<String>? = null
        val catalog = MediaCatalog { _, columns, options, _ ->
            args = options.getStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS)?.toList()
            MatrixCursor(columns).apply {
                addRow(arrayOf<Any?>(7L, "Download/", 2L, 3L))
                addRow(arrayOf<Any?>(6L, "Other/", 2L, 3L)) // provider ignored required ordering
            }
        }
        val old = MediaCursor("old-db", 100L, 100L, 0L)
        assertNull(catalog.generationChanges(volume, old, MediaGeneration("new-db", 9L)))
        assertEquals(listOf("0", "0", "9", "0", "9"), args)
        val empty = MediaCatalog { _, columns, _, _ -> MatrixCursor(columns) }
        val page = checkNotNull(empty.generationChanges(volume, old, MediaGeneration("new-db", 9L)))
        assertTrue(page.uncertainEmpty)
        assertTrue(page.parents.isEmpty())
    }

    @Test fun generationWatermarkAvoidsQueryWhenNoProviderChange() = runBlocking {
        val catalog = MediaCatalog { _, _, _, _ -> error("unchanged provider must not query") }
        val cursor = MediaCursor("db", 9L, 9L, 0L)
        val page = checkNotNull(catalog.generationChanges(volume, cursor, MediaGeneration("db", 9L)))
        assertEquals(cursor, page.checkpoint)
        assertFalse(page.more || page.uncertainEmpty)
    }

    @Test fun revokedProviderPermissionLeavesFilesystemFallbackAvailable() = runBlocking {
        var calls = 0
        val catalog = MediaCatalog { _, _, _, _ ->
            calls++
            throw SecurityException()
        }
        assertTrue(catalog.directory(volume, download).isEmpty())
        assertTrue(catalog.changedParents(volume, 0).isEmpty())
        assertEquals(2, calls)
    }
}
