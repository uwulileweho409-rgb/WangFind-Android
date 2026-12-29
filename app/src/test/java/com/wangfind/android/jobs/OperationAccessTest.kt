package com.wangfind.android.jobs

import android.app.AppOpsManager
import android.net.Uri
import android.os.Environment
import android.os.Process
import android.os.storage.StorageManager
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.WangFind
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Op
import com.wangfind.android.storage.Boundaries
import com.wangfind.android.storage.Volumes
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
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

/** Isolated synthetic volumes for queue invalidation and file-identity replacement tests. */
abstract class QueueGrantFixture {
    @get:Rule val temp = TemporaryFolder()
    internal val app get() = ApplicationProvider.getApplicationContext<WangFind>()
    internal val queue get() = app.tasks
    internal lateinit var primary: File
    internal lateinit var card: File

    @Before fun prepare() {
        primary = temp.newFolder("internal").canonicalFile
        card = temp.newFolder("removable").canonicalFile
        ShadowEnvironment.addExternalDir(primary.path)
        ShadowEnvironment.addExternalDir(card.path)
        mount("1111-2222")
        authorize(AppOpsManager.MODE_ALLOWED)
        assertEquals(listOf(primary, card), Volumes.list(app).map { it.dir })
        // A launched, authorized application has published its volume grants to the index.
        runBlocking { app.index.setRoots(setOf(primary.path, card.path)) }
    }

    internal fun authorize(mode: Int) {
        shadowOf(requireNotNull(app.getSystemService(AppOpsManager::class.java))).setMode(
            "android:manage_external_storage", app.applicationInfo.uid, app.packageName, mode
        )
    }

    internal fun denyAndRestore() {
        authorize(AppOpsManager.MODE_IGNORED)
        assertFalse(Volumes.granted(app))
        queue.invalidateAccess()
        authorize(AppOpsManager.MODE_ALLOWED)
        assertTrue(Volumes.granted(app))
    }

    internal fun mount(serial: String) {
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

    internal fun original(name: String) = File(primary, name).apply { writeText("source-" + name) }

    internal fun entry(file: File): Entry {
        val stat = requireNotNull(Boundaries.stat(file))
        return Entry(file.path, file.name, stat.directory, stat.bytes, stat.modified, identity = stat.identity)
    }

    internal suspend fun prompt(name: String) =
        withTimeout(15_000) { queue.collision.filterNotNull().first { it.name == name } }

    /** A fresh authorized marker must run after every older ticket has been consumed. */
    internal suspend fun barrier() {
        val marker = File(primary, "new-session-marker")
        assertTrue(queue.submit(Command.Create(primary, marker.name, false)))
        withTimeout(15_000) {
            combine(queue.rows, queue.progress) { rows, progress ->
                rows.none(QueueRow::running) && progress == null
            }.first { it }
        }
        assertTrue(marker.isFile)
        assertNull(queue.collision.value)
        assertNull(queue.retry.value)
    }

}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = WangFind::class)
class OperationAccessTest : QueueGrantFixture() {
    private val input = Uri.parse("content://com.wangfind.test.synthetic/received")

    private fun incoming(target: File): Command.Incoming =
        Command.Incoming(target, input, destinationScope = MutationScope.captureDirectory(target, Volumes.list(app)))

    private fun provider(open: () -> InputStream) {
        shadowOf(app.contentResolver).registerInputStreamSupplier(input) { open() }
    }

    private fun destination() = Files.createDirectory(card.toPath().resolve("chosen")).toFile()

    private fun replace(target: File): File {
        val prior = Files.move(target.toPath(), target.toPath().resolveSibling("detached")).toFile()
        Files.createDirectory(target.toPath())
        return prior
    }

    private suspend fun result(command: Command): OpResult = coroutineScope {
        val completion = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.results.first() }
        }
        assertTrue(queue.submit(command))
        completion.await()
    }

    @Test fun aSubfolderPickerRequestCannotBeRetargetedToTheRootUsedToValidateItsMount() = runBlocking {
        val target = destination()
        val request = incoming(target).copy(parent = card)
        val opened = AtomicInteger()
        provider { opened.incrementAndGet(); "external".byteInputStream() }
        assertTrue(result(request).failed)
        assertEquals(0, opened.get())
        assertEquals(listOf(target.name), card.list()!!.toList())
        assertTrue(target.list()!!.isEmpty())
    }

    @Test fun changingTheMediaVolumeDuringOpenCannotCommitIntoTheNewMount() = runBlocking {
        val target = destination()
        val request = incoming(target)
        val closed = AtomicBoolean()
        provider {
            mount("3456-789A")
            object : ByteArrayInputStream("external".toByteArray()) {
                override fun close() {
                    closed.set(true)
                    super.close()
                }
            }
        }
        assertTrue(result(request).failed)
        assertTrue(closed.get())
        assertTrue(target.list()!!.isEmpty())
        assertNull(queue.retry.value)
    }

    @Test fun regrantCannotResumeAConflictOrQueuedTrashAndCreateCommands() = runBlocking {
        val held = original("same")
        val queued = original("queued")
        val existing = File(card, held.name).apply { writeText("older") }
        assertTrue(queue.submit(Command.Files(Op.CUT, listOf(entry(held)), destination = card)))
        val previous = prompt(held.name)
        assertTrue(queue.submit(Command.Files(Op.TRASH, listOf(entry(queued)))))
        assertTrue(queue.submit(Command.Create(card, "before-denial", false)))
        denyAndRestore()
        assertFalse(queue.resolve(previous, "late-dialog-result"))
        barrier()
        assertEquals("source-same", held.readText())
        assertEquals("source-queued", queued.readText())
        assertEquals("older", existing.readText())
        assertEquals(listOf(held.name), card.list()!!.toList())
        assertFalse(File(primary, ".wangfind-trash").exists())
    }

    @Test fun anExplicitlyCancelledQueuedDeleteDoesNotCancelTheUnrelatedActivePrompt() = runBlocking {
        val held = original("prompt")
        val kept = original("keep")
        assertTrue(queue.submit(Command.Create(primary, held.name, false)))
        prompt(held.name)
        assertTrue(queue.submit(Command.Files(Op.TRASH, listOf(entry(kept)))))
        val waiting = queue.rows.value.single { it.title == "移入回收站" }
        queue.cancel(waiting.id)
        assertEquals(held.name, queue.collision.value?.name)
        queue.resolve(queue.collision.value, null)
        barrier()
        assertEquals("source-keep", kept.readText())
        assertEquals("source-prompt", held.readText())
        assertFalse(File(primary, ".wangfind-trash").exists())
    }

    @Test fun revocationClearsThePreviousSessionsRetryEvenWhenTheOriginalHasReturned() = runBlocking {
        val file = original("resumable")
        val selection = Command.Files(Op.COPY, listOf(entry(file)), destination = card)
        val request = selection.copy(destinationScope = MutationScope.capture(selection, Volumes.list(app)))
        val saved = Files.move(file.toPath(), primary.toPath().resolve("away"))
        assertTrue(result(request).failed)
        assertNotNull(queue.retry.value)
        val originalTicket = requireNotNull(queue.retry.value).id
        denyAndRestore()
        assertNull(queue.retry.value)
        Files.move(saved, file.toPath())
        queue.retryLast(originalTicket)
        barrier()
        assertEquals("source-resumable", file.readText())
        assertTrue(card.list()!!.isEmpty())
    }

    @Test fun retryWithAnOriginalProofRejectsAnEqualLengthSameTimeReplacement() = runBlocking {
        val source = original("pinned")
        val chosen = entry(source).copy(identity = "")
        val before = Files.getLastModifiedTime(source.toPath())
        val selection = Command.Files(Op.COPY, listOf(chosen), destination = card)
        val request = selection.copy(destinationScope = MutationScope.capture(selection, Volumes.list(app)))
        val saved = Files.move(source.toPath(), primary.toPath().resolve("detached"))
        assertTrue(result(request).failed)
        assertNotNull(queue.retry.value)
        source.writeText("x".repeat(chosen.size.toInt()))
        Files.setLastModifiedTime(source.toPath(), before)
        assertNotEquals(Files.readAttributes(saved, "basic:fileKey")["fileKey"],
            Files.readAttributes(source.toPath(), "basic:fileKey")["fileKey"])
        assertEquals(chosen.size, source.length())
        assertEquals(before, Files.getLastModifiedTime(source.toPath()))
        queue.retryLast(requireNotNull(queue.retry.value).id)
        barrier()
        assertEquals("source-pinned", saved.toFile().readText())
        assertEquals("x".repeat(chosen.size.toInt()), source.readText())
        assertTrue(card.list()!!.isEmpty())
    }

    @Test fun noInitialFileProofDisallowsRetryEvenWhenThePathLaterExists() = runBlocking {
        val source = original("unproved")
        val chosen = entry(source).copy(identity = "")
        val before = Files.getLastModifiedTime(source.toPath())
        val saved = Files.move(source.toPath(), primary.toPath().resolve("detached"))
        val request = Command.Files(Op.COPY, listOf(chosen), destination = card)
        assertTrue(result(request).failed)
        assertNull(queue.retry.value)
        source.writeText("x".repeat(chosen.size.toInt()))
        Files.setLastModifiedTime(source.toPath(), before)
        queue.retryLast(queue.rows.value.single().id)
        barrier()
        assertEquals("source-unproved", saved.toFile().readText())
        assertEquals("x".repeat(chosen.size.toInt()), source.readText())
        assertTrue(card.list()!!.isEmpty())
    }

    @Test fun anAuthorizedFolderSurvivesNormalChildChangesWhileThePickerIsOpen() = runBlocking {
        val target = destination()
        val pending = incoming(target)
        val unrelated = File(target, "existing").apply { writeText("untouched") }
        val closed = AtomicBoolean()
        provider {
            object : ByteArrayInputStream("authorized-data".toByteArray()) {
                override fun close() {
                    closed.set(true)
                    super.close()
                }
            }
        }
        val outcome = result(pending)
        assertFalse(outcome.failed)
        val imported = requireNotNull(outcome.location)
        assertTrue(closed.get())
        assertEquals(target, imported.parentFile)
        assertEquals("authorized-data", imported.readText())
        assertEquals("untouched", unrelated.readText())
    }

    @Test fun aPickerResultCannotBindToARecreatedFolderAtTheSamePath() = runBlocking {
        val target = destination()
        val request = incoming(target)
        val previous = replace(target)
        val opened = AtomicInteger()
        provider { opened.incrementAndGet(); "external".byteInputStream() }
        assertTrue(result(request).failed)
        assertEquals(0, opened.get())
        assertTrue(previous.list()!!.isEmpty() && target.list()!!.isEmpty())
        assertNull(queue.retry.value)
    }

    @Test fun aPickerTargetCannotBeReplacedWithAnUnrelatedButAccessibleFolder() = runBlocking {
        val target = destination()
        val other = Files.createDirectory(card.toPath().resolve("other")).toFile()
        val request = incoming(target).copy(parent = other)
        val opened = AtomicInteger()
        provider { opened.incrementAndGet(); "external".byteInputStream() }
        assertTrue(result(request).failed)
        assertEquals(0, opened.get())
        assertTrue(other.list()!!.isEmpty() && target.list()!!.isEmpty())
    }

    @Test fun changingTheMountedCardIdentityWhilePickingCannotRedirectAnImport() = runBlocking {
        val target = destination()
        val request = incoming(target)
        mount("9999-ABCD")
        val opened = AtomicInteger()
        provider { opened.incrementAndGet(); "external".byteInputStream() }
        assertTrue(result(request).failed)
        assertEquals(0, opened.get())
        assertTrue(target.list()!!.isEmpty())
    }

    @Test fun providerReturningFromOpenCannotRebindAnAlreadyValidatedDirectory() = runBlocking {
        val target = destination()
        val request = incoming(target)
        val closed = AtomicBoolean()
        val opened = AtomicInteger()
        provider {
            opened.incrementAndGet()
            replace(target)
            object : ByteArrayInputStream("untrusted".toByteArray()) {
                override fun close() {
                    closed.set(true)
                    super.close()
                }
            }
        }
        val outcome = result(request)
        assertEquals(1, opened.get())
        assertTrue(closed.get())
        assertTrue(outcome.failed)
        assertTrue(target.list()!!.isEmpty())
        assertTrue(File(card, "detached").list()!!.isEmpty())
        assertNull(queue.retry.value)
    }

    @Test fun revokedDuringProviderOpenCannotCommitAfterAnImmediateRegrant() = runBlocking {
        interruptedImport(whileReading = false)
    }

    @Test fun revokedDuringAStagedReadPreservesSourceAndRemovesOnlyItsPartialOutput() = runBlocking {
        interruptedImport(whileReading = true)
    }

    private suspend fun interruptedImport(whileReading: Boolean) {
        val target = destination()
        val kept = File(target, "untouched").apply { writeText("existing data") }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = AtomicBoolean()
        val source = original("provider-source")
        fun pause() {
            entered.countDown()
            check(release.await(15, TimeUnit.SECONDS))
        }
        provider {
            if (!whileReading) pause()
            object : ByteArrayInputStream(source.readBytes()) {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (whileReading) pause()
                    return super.read(buffer, offset, length)
                }

                override fun close() {
                    closed.set(true)
                    super.close()
                }
            }
        }
        assertTrue(queue.submit(incoming(target)))
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            assertTrue(queue.submit(Command.Files(Op.TRASH, listOf(entry(kept)))))
            denyAndRestore()
        } finally {
            release.countDown()
        }
        barrier()
        assertTrue(closed.get())
        assertEquals("source-provider-source", source.readText())
        assertEquals("existing data", kept.readText())
        assertEquals(listOf(kept.name), target.list()!!.toList())
        assertFalse(File(card, ".wangfind-trash").exists())
    }
}
