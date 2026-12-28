package com.wangfind.android.jobs

import android.app.AppOpsManager
import android.os.Environment
import android.os.Process
import android.os.storage.StorageManager
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.WangFind
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Op
import com.wangfind.android.ops.FileOps
import com.wangfind.android.storage.Boundaries
import com.wangfind.android.storage.Volumes
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowEnvironment
import org.robolectric.shadows.StorageVolumeBuilder

/** End-to-end command queue with an actual writer, real temporary files and two synthetic volumes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = WangFind::class)
class OperationQueueRecoveryTest {
    @get:Rule val temp = TemporaryFolder()
    private val app get() = ApplicationProvider.getApplicationContext<WangFind>()
    private val queue get() = app.tasks
    private lateinit var primary: File
    private lateinit var card: File

    @Before fun prepare() {
        primary = temp.newFolder("internal").canonicalFile
        card = temp.newFolder("removable").canonicalFile
        ShadowEnvironment.addExternalDir(primary.path)
        ShadowEnvironment.addExternalDir(card.path)
        mount("1111-2222")
        authorize(AppOpsManager.MODE_ALLOWED)
        assertEquals(listOf(primary, card), Volumes.list(app).map { it.dir })
    }

    private fun authorize(mode: Int) {
        shadowOf(requireNotNull(app.getSystemService(AppOpsManager::class.java))).setMode(
            "android:manage_external_storage", app.applicationInfo.uid, app.packageName, mode
        )
    }

    private fun mount(serial: String) {
        val manager = shadowOf(requireNotNull(app.getSystemService(StorageManager::class.java)))
        manager.resetStorageVolumeList()
        val owner = Process.myUserHandle()
        manager.addStorageVolume(
            StorageVolumeBuilder("primary", primary, "Internal", owner, Environment.MEDIA_MOUNTED)
                .setIsPrimary(true).build()
        )
        manager.addStorageVolume(
            StorageVolumeBuilder(serial, card, "Removable", owner, Environment.MEDIA_MOUNTED)
                .setIsPrimary(false).setIsRemovable(true).setFsUuid(serial).build()
        )
    }

    @After fun stopWorkersBeforeRemovingSyntheticVolumes() {
        runBlocking { withTimeout(15_000) { app.processScope.coroutineContext.job.cancelAndJoin() } }
        app.index.close()
    }

    private fun original(name: String) = File(primary, name).apply { writeText("source-" + name) }

    private fun entry(file: File): Entry {
        val stat = requireNotNull(Boundaries.stat(file))
        return Entry(file.path, file.name, stat.directory, stat.bytes, stat.modified, identity = stat.identity)
    }

    private suspend fun prompt(name: String) =
        withTimeout(15_000) { queue.collision.filterNotNull().first { it.name == name } }

    private suspend fun finished() {
        withTimeout(15_000) { queue.rows.first { it.isNotEmpty() && it.none(QueueRow::running) } }
    }

    @Test fun multiItemRenameSkipAndCancelKeepCompletedOutputsOnly() = runBlocking {
        val files = listOf("a", "b", "c").map(::original)
        files.forEach { File(card, it.name).writeText("existing-" + it.name) }
        assertTrue(queue.submit(Command.Files(Op.COPY, files.map(::entry), destination = card)))
        assertTrue(prompt("a").canRename)
        queue.resolve(queue.collision.value, "first-copy")
        assertTrue(prompt("b").canSkip)
        queue.resolve(queue.collision.value, "")
        assertTrue(prompt("c").canSkip)
        queue.cancel()
        finished()
        assertNull(queue.collision.value)
        assertNull(queue.retry.value)
        assertEquals("source-a", File(card, "first-copy").readText())
        assertEquals(setOf("a", "b", "c", "first-copy"), card.list()!!.toSet())
        files.forEach {
            assertEquals("source-" + it.name, it.readText())
            assertEquals("existing-" + it.name, File(card, it.name).readText())
        }
        assertTrue(queue.submit(Command.Create(card, "after-cancel", false)))
        finished()
        assertTrue(File(card, "after-cancel").isFile)
    }

    @Test fun retryIncludesOnlyUnfinishedSelectionAndNeverRewritesPreviousOutput() = runBlocking {
        val first = original("first")
        val missing = original("second")
        val selection = Command.Files(Op.COPY, listOf(entry(first), entry(missing)), destination = card)
        // Missing while queued is recoverable only if the selection already carried an object proof.
        val command = selection.copy(destinationScope = MutationScope.capture(selection, Volumes.list(app)))
        val saved = Files.move(missing.toPath(), File(primary, "saved").toPath())
        val failure = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.results.first() }
        }
        assertTrue(queue.submit(command))
        assertTrue(failure.await().failed)
        assertEquals(listOf(command.entries.last()), (queue.retry.value as Command.Files).entries)
        val output = File(card, first.name)
        assertEquals(first.readText(), output.readText())
        output.writeText("later user edit")
        Files.move(saved, missing.toPath())
        queue.retryLast()
        finished()
        assertEquals("later user edit", output.readText())
        assertEquals(missing.readText(), File(card, missing.name).readText())
        assertNull(queue.retry.value)
    }

    @Test fun revocationWhileChoosingAConflictCannotCommitTheAlternativeName() = runBlocking {
        val input = original("same")
        val existing = File(card, input.name).apply { writeText("old") }
        assertTrue(queue.submit(Command.Files(Op.CUT, listOf(entry(input)), destination = card)))
        prompt(input.name)
        authorize(AppOpsManager.MODE_IGNORED)
        assertFalse(Volumes.granted(app))
        queue.resolve(queue.collision.value, "other")
        finished()
        assertEquals("source-same", input.readText())
        assertEquals("old", existing.readText())
        assertFalse(File(card, "other").exists())
        assertNull(queue.retry.value)
    }

    @Test fun aQueuedDestructiveSelectionIsFrozenAtSubmission() = runBlocking {
        val requested = original("selected")
        val unrelated = original("other")
        assertTrue(queue.submit(Command.Create(primary, requested.name, false)))
        prompt(requested.name)
        val mutable = mutableListOf(entry(requested))
        assertTrue(queue.submit(Command.Files(Op.TRASH, mutable)))
        mutable[0] = entry(unrelated)
        queue.resolve(queue.collision.value, null)
        finished()
        assertTrue(unrelated.isFile)
        assertEquals("source-other", unrelated.readText())
        assertFalse(requested.exists())
        val ops = FileOps(listOf(primary, card), File(app.filesDir, "recovery"))
        val row = ops.listTrash().single()
        assertEquals(requested, row.original)
        assertEquals("source-selected", ops.restore(row.id).readText())
    }

    @Test fun sameMountPathWithANewCardCannotReceiveTheWaitingMove() = runBlocking {
        val input = original("same")
        File(card, input.name).writeText("old")
        val oldVolume = Volumes.list(app).single { it.dir == card }
        assertTrue(queue.submit(Command.Files(Op.CUT, listOf(entry(input)), destination = card)))
        prompt(input.name)
        val detached = Files.move(card.toPath(), File(temp.root, "detached").toPath()).toFile()
        Files.createDirectory(card.toPath())
        mount("3333-4444")
        val newVolume = Volumes.list(app).single { it.dir == card }
        assertEquals(oldVolume.root, newVolume.root)
        assertNotEquals(oldVolume.mediaName, newVolume.mediaName)
        queue.resolve(queue.collision.value, "new-name")
        finished()
        assertEquals("old", File(detached, input.name).readText())
        assertTrue(input.isFile)
        assertEquals("source-same", input.readText())
        assertTrue(card.listFiles()!!.isEmpty())
        assertNull(queue.retry.value)
    }

    @Test fun samePathWithAReplacedDestinationDirectoryCannotReceiveAnEarlierSelection() = runBlocking {
        val input = original("same")
        val parent = Files.createDirectory(card.toPath().resolve("folder")).toFile()
        File(parent, input.name).writeText("old")
        assertTrue(queue.submit(Command.Files(Op.COPY, listOf(entry(input)), destination = parent)))
        prompt(input.name)
        val previous = Files.move(parent.toPath(), card.toPath().resolve("detached")).toFile()
        Files.createDirectory(parent.toPath())
        queue.resolve(queue.collision.value, "other")
        finished()
        assertEquals("old", File(previous, input.name).readText())
        assertEquals("source-same", input.readText())
        assertTrue(parent.listFiles()!!.isEmpty())
        assertNull(queue.retry.value)
    }

    @Test fun failureAfterCrossVolumePublishDoesNotPromptForAnotherCopyOrOfferReplay() = runBlocking {
        val input = original("input")
        val recovery = File(app.filesDir, "recovery")
        assertTrue(recovery.createNewFile())
        recovery.writeText("unavailable")
        val outcome = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.results.first() }
        }
        assertTrue(queue.submit(Command.Files(Op.CUT, listOf(entry(input)), destination = card)))
        val state = withTimeout(15_000) {
            combine(queue.collision, queue.rows) { collision, rows -> collision to rows }.first { (prompt, rows) ->
                prompt != null || rows.isNotEmpty() && rows.none { it.running }
            }
        }
        if (state.first != null) queue.resolve(queue.collision.value, null)
        val result = outcome.await()
        assertEquals("source-input", input.readText())
        assertEquals("source-input", File(card, input.name).readText())
        assertEquals("unavailable", recovery.readText())
        assertNull(state.first)
        assertTrue(result.failed)
        assertTrue(result.message.contains("原位置"))
        assertNull(queue.retry.value)
    }
}
