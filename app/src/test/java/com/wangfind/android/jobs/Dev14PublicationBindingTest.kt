package com.wangfind.android.jobs

import android.os.Environment
import com.wangfind.android.ListingFileIdentity
import com.wangfind.android.WangFind
import com.wangfind.android.model.Op
import com.wangfind.android.ops.FileOps
import com.wangfind.android.ops.TRASH
import com.wangfind.android.ops.matches
import com.wangfind.android.ops.stat
import com.wangfind.android.storage.Browser
import com.wangfind.android.storage.Volumes
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowEnvironment

/** The live grant lookup before opening FileOps can outlive an already checked selection. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = WangFind::class,
    shadows = [Dev14PublicationBindingTest.PublicationGrant::class, ListingFileIdentity::class])
class Dev14PublicationBindingTest : QueueGrantFixture() {
    @Implements(Environment::class)
    class PublicationGrant : ShadowEnvironment() {
        companion object {
            val pending = AtomicReference<(() -> Unit)?>(null)

            @JvmStatic @Implementation
            fun isExternalStorageManager(): Boolean {
                val allowed: Boolean = Shadow.directlyOn(Environment::class.java, "isExternalStorageManager")
                if (allowed && pending.get() != null) {
                    // Ignore earlier readiness checks, background scans and checks inside FileOps.
                    // Count neither global grant queries nor asynchronous callbacks.
                    val caller = Thread.currentThread().stackTrace.firstOrNull {
                        it.className == OperationQueue::class.java.name ||
                            it.className.startsWith("com.wangfind.android.ops.")
                    }
                    if (caller?.methodName == "publish") pending.getAndSet(null)?.invoke()
                }
                return allowed
            }
        }
    }

    @Before fun exposeSelectedFileInodes() { ListingFileIdentity.root = primary }

    @After fun clearObserver() {
        PublicationGrant.pending.set(null)
        ListingFileIdentity.root = null
    }

    private suspend fun submit(command: Command, duringGrant: () -> Unit): OpResult = coroutineScope {
        val fired = AtomicBoolean()
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.results.first() }
        }
        PublicationGrant.pending.set {
            duringGrant()
            fired.set(true)
        }
        assertTrue(queue.submit(command))
        result.await().also {
            assertTrue("The publication grant query was not intercepted", fired.get())
            assertNull(queue.collision.value)
            assertNull(queue.retry.value)
        }
    }

    private fun rejected(result: OpResult) {
        assertTrue(result.message, result.failed)
        assertNull(result.location)
        assertTrue(result.recover.isEmpty())
    }

    private fun replaceSource(op: Op, keyed: Boolean = true, folder: Boolean = false) = runBlocking {
        val selected = File(primary, "selected")
        val child = if (folder) File(selected, "inner/report").apply { check(parentFile!!.mkdirs()) }
            else selected
        child.writeText("original")
        val row = entry(selected)
        val item = if (keyed) row else MutationScope.bindReadKeys(
            listOf(row.copy(identity = "")), Volumes.list(app)
        ).single().also { assertNotNull(it.readKey) }
        if (!folder) assertEquals(keyed, item.identity.isNotBlank())
        val before = child.toPath().stat()
        val rootBefore = selected.toPath().stat()
        val held = File(temp.root, "held")
        // Put the changed ZIP input last. Checking only the output's parent or first input is insufficient.
        val other = if (op == Op.ZIP) original("companion") else null
        val inputs = listOfNotNull(other?.let(::entry), item)
        val target = if (op == Op.RENAME || op == Op.ZIP) null else card
        val name = if (op == Op.ZIP) "result.zip" else "result"
        val result = submit(Command.Files(op, inputs, name, target)) {
            Files.move(child.toPath(), held.toPath())
            child.writeText("replaced")
            Files.setLastModifiedTime(child.toPath(), before.lastModifiedTime())
            val after = child.toPath().stat()
            assertEquals(before.size(), after.size())
            assertEquals(before.lastModifiedTime(), after.lastModifiedTime())
            assertNotEquals(before.fileKey(), after.fileKey())
            if (folder) assertTrue(rootBefore.matches(selected.toPath().stat()))
        }
        assertEquals("original", held.readText())
        assertEquals(setOfNotNull(selected, other), primary.listFiles()!!.toSet())
        other?.let { assertEquals("source-companion", it.readText()) }
        assertEquals("replaced", child.readText())
        assertTrue(card.listFiles()!!.isEmpty())
        rejected(result)
    }

    @Test fun copyDoesNotAdoptTheReplacementAtTheOriginalPath() = replaceSource(Op.COPY)

    @Test fun renameDoesNotAdoptTheReplacementAtTheOriginalPath() = replaceSource(Op.RENAME)

    @Test fun moveRetainsTheOriginalReadKeyForAnUnkeyedFile() = replaceSource(Op.CUT, keyed = false)

    @Test fun moveStillRejectsAReplacedChildUnderAnUnchangedFolder() = replaceSource(Op.CUT, folder = true)

    @Test fun zipRechecksEverySourceWhenTheLastOneWasReplaced() = replaceSource(Op.ZIP)

    @Test fun unchangedSelectionCanStillBeCopied() = runBlocking {
        val file = original("report")
        val result = submit(Command.Files(Op.COPY, listOf(entry(file)), destination = card)) {}
        assertFalse(result.message, result.failed)
        assertEquals("source-report", file.readText())
        assertEquals("source-report", File(card, file.name).readText())
    }

    private suspend fun replaceDestination(command: Command, folder: File) {
        val detached = File(temp.root, "detached")
        val result = submit(command) {
            Files.move(folder.toPath(), detached.toPath())
            check(folder.mkdir())
            assertNotEquals(detached.toPath().stat().fileKey(), folder.toPath().stat().fileKey())
        }
        assertTrue(folder.listFiles()!!.isEmpty())
        assertTrue(detached.listFiles()!!.isEmpty())
        rejected(result)
    }

    @Test fun createDoesNotFollowTheReplacementDestination() = runBlocking {
        val folder = File(primary, "chosen").apply { check(mkdir()) }
        replaceDestination(Command.Create(folder, "new.txt", false), folder)
    }

    private fun replaceParent(op: Op) = runBlocking {
        val source = original("report")
        val folder = File(primary, "chosen").apply { check(mkdir()) }
        val ops = FileOps(listOf(primary, card), File(app.filesDir, "recovery"))
        val saved = if (op == Op.RESTORE) ops.trash(source) else null
        val item = saved?.let { Browser.trash(it) } ?: entry(source)
        replaceDestination(Command.Files(op, listOf(item), destination = folder), folder)
        if (saved == null) {
            assertEquals("source-report", source.readText())
            assertTrue(ops.listTrash().isEmpty())
        } else {
            assertFalse(source.exists())
            assertEquals(saved, ops.listTrash().single())
            assertEquals("source-report", File(primary, "$TRASH/${saved.id}/data").readText())
        }
    }

    @Test fun moveDoesNotFollowTheReplacementDestination() = replaceParent(Op.CUT)

    @Test fun restoreDoesNotFollowTheReplacementDestination() = replaceParent(Op.RESTORE)

    @Test fun aSavedCopyRequestCannotChangeItsDestinationToAnotherFolder() =
        changedCopyDestination(toRoot = false)

    @Test fun aSavedCopyRequestCannotUseAnUnselectedVolumeRoot() =
        changedCopyDestination(toRoot = true)

    private fun changedCopyDestination(toRoot: Boolean) = runBlocking {
        val source = original("keep.txt")
        val chosen = File(primary, "chosen").apply { assertTrue(mkdir()) }
        val other = if (toRoot) card else File(primary, "other").apply { assertTrue(mkdir()) }
        val copy = Command.Files(Op.COPY, listOf(entry(source)), destination = chosen)
        val bound = MutationScope.capture(copy, Volumes.list(app))
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.results.first() }
        }
        assertTrue(queue.submit(copy.copy(destination = other, destinationScope = bound)))
        val completed = result.await()
        assertEquals("source-keep.txt", source.readText())
        assertTrue(chosen.list()!!.isEmpty())
        assertTrue(other.list()!!.isEmpty())
        rejected(completed)
        assertNull(queue.retry.value)
    }
}
