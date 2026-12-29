package com.wangfind.android.jobs

import android.app.AppOpsManager
import com.wangfind.android.WangFind
import com.wangfind.android.model.Op
import com.wangfind.android.storage.Volumes
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** All files belong to QueueGrantFixture's two disposable roots. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = WangFind::class)
class DeniedMutationTest : QueueGrantFixture() {
    private class Original(private val file: File) {
        private fun attributes() =
            Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        private val before = attributes()
        private val bytes = file.readBytes()

        fun verify() {
            val now = attributes()
            assertTrue(file.name, now.isRegularFile)
            before.fileKey()?.let { assertEquals(file.name, it, now.fileKey()) }
            assertEquals(file.name, before.lastModifiedTime(), now.lastModifiedTime())
            assertArrayEquals(file.name, bytes, file.readBytes())
        }
    }

    private suspend fun reject(request: Command) = coroutineScope {
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(15_000) { queue.results.first() }
        }
        assertTrue(queue.submit(request))
        val failure = result.await()
        assertTrue(request.title, failure.failed)
        assertTrue(failure.recover.isEmpty())
        assertNull(failure.location)
        assertNull(queue.collision.value)
        assertNull(queue.retry.value)
    }

    @Test fun alreadyDeniedStorageRejectsNewMutationsAndNeverReplaysAfterGrant() = runBlocking {
        val source = original("source.bin")
        val other = File(card, "sibling.bin").apply { writeText("unrelated") }
        val archive = File(primary, "input.zip").apply {
            ZipOutputStream(outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("source.bin"))
                zip.write(source.readBytes())
                zip.closeEntry()
            }
        }
        val originals = listOf(source, other, archive).map(::Original)
        val items = listOf(entry(source))
        val requests = listOf(
            Command.Create(card, "created", directory = true),
            Command.Create(card, "created.bin", directory = false),
            Command.Files(Op.COPY, items, destination = card),
            Command.Files(Op.CUT, items, destination = card),
            Command.Files(Op.RENAME, items, name = "renamed.bin"),
            Command.Files(Op.TRASH, items),
            Command.Files(Op.ZIP, items, name = "packed.zip"),
            Command.Files(Op.UNZIP, listOf(entry(archive)), name = "extracted"),
        )
        // Unlike an in-flight revocation, no ticket existed when access was denied.
        // The queue itself must reject the requests even without an observer callback.
        authorize(AppOpsManager.MODE_IGNORED)
        assertFalse(Volumes.granted(app))
        assertTrue(Volumes.list(app).isEmpty())
        for (request in requests) {
            reject(request)
            originals.forEach { it.verify() }
            assertEquals(setOf(source.name, archive.name), primary.list()!!.toSet())
            assertEquals(listOf(other.name), card.list()!!.toList())
        }
        authorize(AppOpsManager.MODE_ALLOWED)
        queue.rows.value.forEach { queue.retryLast(it.id) }
        barrier()
        originals.forEach { it.verify() }
        assertEquals(setOf(source.name, archive.name, "new-session-marker"), primary.list()!!.toSet())
        assertEquals(listOf(other.name), card.list()!!.toList())
    }

    @Test fun savedDirectoryProofCannotSubstituteForCurrentStorageAccess() = runBlocking {
        val source = original("earlier.bin")
        val original = Original(source)
        val move = Command.Files(Op.CUT, listOf(entry(source)), destination = card)
        val proof = MutationScope.capture(move, Volumes.list(app))
        authorize(AppOpsManager.MODE_IGNORED)
        assertFalse(Volumes.granted(app))
        reject(move.copy(destinationScope = proof))
        original.verify()
        assertEquals(listOf(source.name), primary.list()!!.toList())
        assertTrue(card.list()!!.isEmpty())
        authorize(AppOpsManager.MODE_ALLOWED)
        queue.retryLast(queue.rows.value.single().id)
        barrier()
        original.verify()
        assertTrue(card.list()!!.isEmpty())
    }

    @Test fun stoppingTheActiveMoveRejectsItsLateConflictAnswerWithoutTouchingEitherFile() = runBlocking {
        val source = original("same.bin")
        val existing = File(card, source.name).apply { writeText("older target") }
        val originals = listOf(source, existing).map(::Original)
        assertTrue(queue.submit(Command.Files(Op.CUT, listOf(entry(source)), destination = card)))
        val decision = prompt(source.name)
        val ticket = queue.rows.value.single { it.running }
        queue.cancel(ticket.id)
        barrier()
        assertFalse(queue.resolve(decision, "late.bin"))
        originals.forEach { it.verify() }
        assertEquals(setOf(source.name, "new-session-marker"), primary.list()!!.toSet())
        assertEquals(listOf(existing.name), card.list()!!.toList())
    }
}
