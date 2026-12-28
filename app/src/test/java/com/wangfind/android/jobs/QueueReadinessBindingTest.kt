package com.wangfind.android.jobs

import android.app.AppOpsManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.MatrixCursor
import android.net.Uri
import android.provider.MediaStore
import com.wangfind.android.WangFind
import com.wangfind.android.model.Op
import com.wangfind.android.ops.stat
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A real resolver query can outlive the original selection, even without a conflict dialog. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = WangFind::class)
class QueueReadinessBindingTest : QueueGrantFixture() {
    class Media : ContentProvider() {
        var duringQuery: (Array<out String>?) -> Unit = {}
        override fun onCreate() = true
        override fun getType(uri: Uri) = "application/octet-stream"
        override fun query(
            uri: Uri, projection: Array<out String>?, selection: String?,
            selectionArgs: Array<out String>?, sortOrder: String?
        ): MatrixCursor {
            duringQuery(selectionArgs)
            return MatrixCursor(requireNotNull(projection))
        }
        override fun insert(uri: Uri, values: ContentValues?): Uri = error("read only")
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
            error("read only")
        override fun update(
            uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?
        ): Int = error("read only")
    }

    private suspend fun submit(
        request: Command.Files, duringLastQuery: () -> Unit
    ): OpResult = coroutineScope {
        val info = ProviderInfo().apply { authority = MediaStore.AUTHORITY }
        val media = Robolectric.buildContentProvider(Media::class.java).create(info).get()
        val fired = AtomicBoolean()
        media.duringQuery = { paths ->
            if (paths?.contains(request.entries.last().path) == true && fired.compareAndSet(false, true)) {
                duringLastQuery()
            }
        }
        val completion = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.results.first() }
        }
        assertTrue(queue.submit(request))
        completion.await().also { assertTrue("MediaStore must be queried", fired.get()) }
    }

    private suspend fun replacement(op: Op) {
        val first = original("report")
        val selected = if (op == Op.TRASH) listOf(first) else listOf(first, original("second"))
        val request = Command.Files(op, selected.map { entry(it).copy(identity = "") }, "bundle")
        val saved = File(primary, "original")
        val stamp = first.toPath().stat()
        val substitute = "x".repeat(first.length().toInt())
        val result = submit(request) {
            Files.move(first.toPath(), saved.toPath())
            first.writeText(substitute)
            Files.setLastModifiedTime(first.toPath(), stamp.lastModifiedTime())
        }
        assertEquals("source-report", saved.readText())
        assertTrue("The replacement must remain at its own path", first.isFile)
        assertEquals(substitute, first.readText())
        if (selected.size > 1) assertEquals("source-second", selected.last().readText())
        assertEquals((selected + saved).toSet(), primary.listFiles()!!.toSet())
        assertTrue(result.failed)
        assertNull(result.location)
        assertTrue(result.recover.isEmpty())
        assertNull(queue.retry.value)
    }

    @Test fun trashCannotRetireAReplacementAfterTheMediaCheck() = runBlocking { replacement(Op.TRASH) }

    @Test fun batchRenameMustRecheckEarlierSourcesAfterTheLastQuery() = runBlocking {
        replacement(Op.BATCH_RENAME)
    }

    @Test fun zipMustRecheckEarlierSourcesAfterTheLastQuery() = runBlocking { replacement(Op.ZIP) }

    @Test fun aRevokedGrantVetoesTrashBeforeTheMonitorCallbackArrives() = runBlocking {
        val source = original("report")
        val result = submit(Command.Files(Op.TRASH, listOf(entry(source)))) {
            authorize(AppOpsManager.MODE_IGNORED)
        }
        assertEquals(setOf(source), primary.listFiles()!!.toSet())
        assertEquals("source-report", source.readText())
        assertTrue(result.failed)
        assertTrue(result.recover.isEmpty())
        assertNull(queue.retry.value)
    }

    @Test fun aCopyCannotBeRedirectedToAReplacementDestinationDuringTheQuery() = runBlocking {
        val source = original("report")
        val target = File(card, "selected").apply { check(mkdir()) }
        val detached = File(card, "detached")
        val result = submit(Command.Files(Op.COPY, listOf(entry(source)), destination = target)) {
            Files.move(target.toPath(), detached.toPath())
            check(target.mkdir())
        }
        assertTrue(detached.listFiles()!!.isEmpty())
        assertTrue(target.listFiles()!!.isEmpty())
        assertEquals("source-report", source.readText())
        assertTrue(result.failed)
        assertNull(result.location)
        assertNull(queue.retry.value)
    }

    @Test fun anUnchangedSelectionCanStillBeCompressed() = runBlocking {
        val sources = listOf(original("report"), original("notes"))
        val result = submit(Command.Files(Op.ZIP, sources.map { entry(it) }, "bundle")) {}
        assertFalse(result.failed)
        val archive = File(primary, "bundle.zip")
        assertEquals(archive, result.location)
        java.util.zip.ZipFile(archive).use { zip ->
            assertEquals(sources.size, zip.size())
            for (source in sources) zip.getInputStream(zip.getEntry(source.name)).use {
                assertArrayEquals(source.readBytes(), it.readBytes())
            }
        }
    }

    @Test fun aLateTargetStillRequiresAnExplicitAlternateName() = runBlocking {
        val source = original("report")
        val existing = File(card, source.name)
        val alternate = File(card, "kept-both")
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            submit(Command.Files(Op.COPY, listOf(entry(source)), destination = card)) {
                existing.writeText("new owner")
            }
        }
        val conflict = prompt(existing.name)
        assertTrue(conflict.canRename)
        assertEquals("new owner", existing.readText())
        assertFalse(alternate.exists())
        assertTrue(queue.resolve(conflict, alternate.name))
        val completed = result.await()
        assertFalse(completed.failed)
        assertEquals(alternate, completed.location)
        assertEquals("source-report", alternate.readText())
        assertEquals("source-report", source.readText())
        assertEquals("new owner", existing.readText())
    }
}
