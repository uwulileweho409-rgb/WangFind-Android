package com.wangfind.android.jobs

import android.content.ContentResolver
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.wangfind.android.WangFind
import com.wangfind.android.index.LifecycleEvidence
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Op
import com.wangfind.android.model.Sort
import com.wangfind.android.storage.Boundaries
import com.wangfind.android.storage.Facts
import com.wangfind.android.storage.MediaCatalog
import com.wangfind.android.storage.ReadOnlyDocuments
import com.wangfind.android.storage.Volume
import com.wangfind.android.storage.Volumes
import java.io.File
import java.io.FileNotFoundException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.FileTime
import java.util.UUID
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Fresh API 31 hosted emulator only. Run separately with -e wfPendingOps true.
 * The first scenario changes only the private index after initial publication.
 * The second exercises a real FUSE hold before the first index observation.
 * Only the producer of a completed synthetic input asks for a scan.
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 31, maxSdkVersion = 31)
class PendingDocumentDeviceTest {
    @Test fun anEarlierGrantAndSelectionCannotOutliveCurrentDownloadEvidence() {
        isolated { exercise() }
    }

    @Test fun aRealPendingFileIsBlockedBeforeTheFirstIndexObservation() {
        isolated { exerciseSystemOnly() }
    }

    private fun isolated(block: suspend Fixture.() -> Unit) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("wfPendingOps") == "true")
        check(Build.VERSION.SDK_INT == 31 && Build.HARDWARE in setOf("ranchu", "goldfish") &&
            Build.PRODUCT.contains("sdk") && Build.SUPPORTED_ABIS.contains("x86_64"))
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as WangFind
        check(Volumes.granted(app))
        val volume = Volumes.list(app).single()
        check(volume.mediaName == MediaStore.VOLUME_EXTERNAL_PRIMARY)
        runBlocking(Dispatchers.IO) {
            val fixture = Fixture(app, volume)
            var primary: Throwable? = null
            try {
                fixture.block()
            } catch (failure: Throwable) {
                primary = failure
                throw failure
            } finally {
                // A retained object can also keep its two parent folders nonempty. Preserve the
                // original failed assertion, including its line number, even if cleanup fails.
                withContext(NonCancellable) {
                    try {
                        fixture.clean()
                    } catch (cleanup: Throwable) {
                        val first = primary ?: throw cleanup
                        first.addSuppressed(cleanup)
                    }
                }
            }
        }
    }

    private class Fixture(private val app: WangFind, private val volume: Volume) {
        private val roots = listOf(volume)
        private val created = linkedMapOf<File, Facts>()
        private val payloads = mutableMapOf<File, ByteArray>()
        private val index = app.index
        private val tasks = app.tasks
        private val resolver = app.contentResolver
        private val catalog = MediaCatalog(app)
        private val released = LifecycleEvidence(writing = false, trashed = false)
        private lateinit var suite: File
        private lateinit var folder: File
        private lateinit var destination: File
        private lateinit var folderId: String

        private fun report(message: String) {
            InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
                putString("stream", "WF_PENDING_OPS $message\n")
            })
        }

        private fun claim(file: File): File {
            val observed = requireNotNull(Boundaries.stat(Boundaries.checked(file, roots, allowRoot = false)))
            check(observed.identity.isNotBlank())
            check(created.put(file, observed) == null)
            return file
        }

        private fun directory(parent: File, name: String): File =
            claim(Files.createDirectory(parent.toPath().resolve(name)).toFile())

        private fun writeInput(name: String, bytes: ByteArray, modified: Long? = null): File {
            checkUnchanged(folder)
            val path = folder.toPath().resolve(name)
            val file = path.toFile()
            if (modified == null) {
                // Preserve the separate, raw FUSE-write experiment before any index observation.
                Files.write(path, bytes, CREATE_NEW)
            } else {
                // Finish the synthetic producer's writes before fixing the original document date.
                // Never change the timestamp or rebind an object after taking the grant snapshot.
                fun stat() = requireNotNull(Boundaries.stat(Boundaries.checked(file, roots, allowRoot = false)))
                val key = FileChannel.open(path, CREATE_NEW, WRITE, NOFOLLOW_LINKS).use { channel ->
                    val opened = stat()
                    check(!opened.directory && opened.identity.isNotBlank())
                    val payload = ByteBuffer.wrap(bytes)
                    while (payload.hasRemaining()) check(channel.write(payload) > 0)
                    channel.force(true)
                    opened.identity
                }
                val closed = stat()
                check(!closed.directory && closed.identity == key && closed.bytes == bytes.size.toLong())
                Files.setAttribute(path, "basic:lastModifiedTime", FileTime.fromMillis(modified), NOFOLLOW_LINKS)
                check(stat() == closed.copy(modified = modified))
            }
            claim(file)
            payloads[file] = bytes
            if (modified != null) check(created.getValue(file).modified == modified)
            return file
        }

        private fun role(file: File) = when {
            ::suite.isInitialized && file == suite -> "suite"
            ::folder.isInitialized && file == folder -> "source_dir"
            ::destination.isInitialized && file == destination -> "destination_dir"
            ::destination.isInitialized && file.parentFile == destination -> "copy"
            else -> "input"
        }

        private fun checkUnchanged(file: File) {
            val expected = created.getValue(file)
            val current = requireNotNull(Boundaries.stat(Boundaries.checked(file, roots, allowRoot = false)))
            val mismatch = when {
                expected.directory != current.directory -> "type"
                expected.identity != current.identity -> "identity"
                !expected.directory && current.bytes != expected.bytes -> "size"
                !expected.directory && current.modified != expected.modified -> "mtime"
                else -> null
            }
            if (mismatch != null) {
                report("object=${role(file)} changed=$mismatch")
                error("Synthetic object changed ($mismatch)")
            }
        }

        private fun checkPayload(file: File) {
            checkUnchanged(file)
            val expected = payloads.getValue(file)
            check(created.getValue(file).bytes == expected.size.toLong())
            Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).buffered().use { stream ->
                check(expected.all { stream.read() == (it.toInt() and 0xff) } && stream.read() == -1) {
                    "Synthetic payload changed"
                }
            }
            checkUnchanged(file)
        }

        /** Only completed files that this fixture exclusively created may be scanned. */
        private suspend fun publish(files: List<File>) {
            val paths = files.map { file ->
                checkPayload(file)
                check(!created.getValue(file).directory)
                file.path
            }
            val done = Channel<Pair<String, Boolean>>(paths.size + 1)
            MediaScannerConnection.scanFile(app, paths.toTypedArray(), null) { path, uri ->
                done.trySend(path.orEmpty() to (uri != null))
            }
            withTimeout(20_000) {
                val outstanding = paths.toMutableSet()
                while (outstanding.isNotEmpty()) {
                    val (path, issued) = done.receive()
                    check(issued && outstanding.remove(path))
                }
                for ((parent, group) in files.groupBy { requireNotNull(it.parentFile) }) {
                    while (true) {
                        val actual = catalog.snapshot(volume, parent).lifecycle
                        if (group.all { actual[it.name] == released }) break
                        delay(100)
                    }
                    group.forEach(::checkUnchanged)
                }
            }
            report("system_ready=" + files.size)
        }

        private fun entry(file: File): Entry {
            val seen = created.getValue(file)
            if (seen.directory) return Entry(file.path, file.name, dir = true, modified = seen.modified,
                identity = seen.identity, root = volume.root)
            return Entry(file.path, file.name, size = seen.bytes, modified = seen.modified,
                identity = seen.identity, root = volume.root, ext = "txt", mime = "text/plain")
        }

        /** Scope all reads to the current randomly named fixture, even after another test failed. */
        private suspend fun verifySearch(ready: Collection<File>, waiting: Collection<File>) {
            suspend fun results(term: String, inbox: Boolean = false, picker: Boolean = false): Set<String> {
                val query = "path:${folder.path}/ ext:txt $term"
                val rows = index.search(query, Sort.NAME, 16, inbox = inbox, allowPending = !picker)
                assertEquals(rows.size, rows.distinctBy { it.path }.size)
                return rows.mapTo(linkedSetOf()) { it.path }
            }
            val normal = ready.map { it.path }.toSet()
            val held = waiting.map { it.path }.toSet()
            assertTrue(normal == results(""))
            assertTrue(normal == results("", inbox = true))
            assertTrue(held == results("is:pending"))
            assertTrue(held == results("状态:待确认"))
            assertTrue(results("is:pending", inbox = true).isEmpty())
            assertTrue(results("状态:待确认", picker = true).isEmpty())
            report("search_ready=${normal.size} search_pending=${held.size}")
        }

        private suspend fun observe(rows: List<Entry>, evidence: Map<String, LifecycleEvidence>) {
            val token = index.begin(volume.root, full = false)
            var committed = false
            try {
                index.upsertObserved(token, rows, evidence)
                committed = true
            } finally {
                index.finish(token, committed)
            }
        }

        private fun read(uri: Uri): ByteArray {
            val descriptor = requireNotNull(resolver.openFileDescriptor(uri, "r"))
            return ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes() }
        }

        private fun children(offset: Int = 0, limit: Int = 64): Map<String, String> {
            val uri = DocumentsContract.buildChildDocumentsUri(app.packageName + ".documents", folderId)
            val args = Bundle().apply {
                putInt(ContentResolver.QUERY_ARG_OFFSET, offset)
                putInt(ContentResolver.QUERY_ARG_LIMIT, limit)
            }
            val columns = arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_DOCUMENT_ID)
            val visible = linkedMapOf<String, String>()
            requireNotNull(resolver.query(uri, columns, args, null)).use { rows ->
                while (rows.moveToNext()) {
                    assertNull(visible.put(rows.getString(0), rows.getString(1)))
                }
            }
            return visible
        }

        private suspend fun execute(request: Command.Files): OpResult = coroutineScope {
            val completed = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(15_000) { tasks.results.first() }
            }
            assertTrue(tasks.submit(request))
            completed.await().also {
                assertNull(tasks.retry.value)
                assertNull(tasks.collision.value)
            }
        }

        suspend fun exerciseSystemOnly() {
            index.setRoots(setOf(volume.root))
            val downloads = Boundaries.checked(File(volume.dir, Environment.DIRECTORY_DOWNLOADS), roots)
            suite = directory(downloads, "wf-media-hold-" + UUID.randomUUID())
            folder = directory(suite, "formal")
            folderId = ReadOnlyDocuments.directoryId(app, folder, roots)
            val payload = "awaiting-system-publication".toByteArray()
            val source = writeInput("final.txt", payload)
            // Android 12 FUSE creates a real pending row for this direct write. No inserted
            // fake provider row, no shell intervention and no app index record are involved.
            withTimeout(12_000) {
                while (catalog.snapshot(volume, folder).lifecycle[source.name]?.writing != true) delay(100)
            }
            assertNull(index.get(source.path))
            report("stage=system_pending")
            assertThrows(FileNotFoundException::class.java) { ReadOnlyDocuments.uri(app, source, roots) }
            assertTrue(children().isEmpty())
            val request = Command.Files(Op.SIZE, listOf(entry(source)))
            val denied = execute(request)
            assertTrue(denied.failed)
            assertNull(denied.size)
            val parentRequest = Command.Files(Op.SIZE, listOf(entry(folder)))
            val deniedParent = execute(parentRequest)
            assertTrue(deniedParent.failed)
            assertNull(deniedParent.size)
            assertNull(index.get(source.path))
            assertEquals(true, catalog.snapshot(volume, folder).lifecycle[source.name]?.writing)
            checkUnchanged(source)
            publish(listOf(source))
            val uri = ReadOnlyDocuments.uri(app, source, roots)
            assertArrayEquals(payload, read(uri))
            assertEquals(mapOf(source.name to DocumentsContract.getDocumentId(uri)), children())
            val allowed = execute(request)
            assertFalse(allowed.failed)
            assertEquals(payload.size.toLong(), requireNotNull(allowed.size))
            val allowedParent = execute(parentRequest)
            assertFalse(allowedParent.failed)
            assertEquals(payload.size.toLong(), requireNotNull(allowedParent.size))
            assertNull(index.get(source.path))
            checkUnchanged(source)
            report("unindexed_parent_denied=1 unindexed_parent_released=1")
            report("system_only_denied=1 system_only_released=1")
        }

        suspend fun exercise() {
            index.setRoots(setOf(volume.root))
            val downloads = Boundaries.checked(File(volume.dir, Environment.DIRECTORY_DOWNLOADS), roots)
            suite = directory(downloads, "wf-pending-" + UUID.randomUUID())
            folder = directory(suite, "documents")
            destination = directory(suite, "out")
            val input = (1..8).map { number ->
                // Distinct, exact whole seconds from 2020-01-01 UTC. No timestamp tolerance.
                writeInput("报告-$number.txt", "synthetic-$number".toByteArray(),
                    modified = 1_577_836_800_000L + number * 1_000L)
            }
            report("producer_synced=8 fixed_mtime=8")
            publish(input)
            folderId = ReadOnlyDocuments.directoryId(app, folder, roots)
            val before = children()
            assertEquals(input.map { it.name }.toSet(), before.keys)
            // Deliberately block the first six real directory entries to exercise limit and offset.
            val ordered = before.keys.map { name -> input.single { it.name == name } }
            val issued = ordered.associateWith { file ->
                ReadOnlyDocuments.uri(app, file, roots).also {
                    assertEquals(before[file.name], DocumentsContract.getDocumentId(it))
                    assertArrayEquals(file.readBytes(), read(it))
                }
            }
            val selections = ordered.associateWith(::entry)
            val states = ordered.take(6).zip(listOf(1, 3, 5, 7, 11, 15)).toMap()
            val controls = ordered.drop(6)
            val previouslyReady = ordered.filter { states[it] != 1 && states[it] != 5 }
            observe(previouslyReady.map { selections.getValue(it) },
                previouslyReady.associate { it.path to released })
            previouslyReady.forEach { assertFalse(requireNotNull(index.get(it.path)).pending) }
            val updates = states.map { (file, code) ->
                selections.getValue(file).copy(pending = code == 1 || code == 3)
            }
            val evidence = states.entries.associate { (file, code) ->
                file.path to LifecycleEvidence(writing = (code and 4) != 0, trashed = (code and 8) != 0)
            }
            observe(updates, evidence)
            report("stage=blocked")
            verifySearch(controls, states.filterValues { it < 8 }.keys)
            for ((file, code) in states) {
                val held = requireNotNull(index.get(file.path))
                assertTrue(held.pending)
                assertEquals((code and 8) != 0, held.hidden)
                val selected = selections.getValue(file)
                assertFalse(selected.pending)
                assertEquals(selected.identity, held.identity)
                assertEquals(selected.size, held.size)
                assertEquals(selected.modified, held.modified)
                checkUnchanged(file)
                assertThrows(FileNotFoundException::class.java) { ReadOnlyDocuments.uri(app, file, roots) }
                assertThrows(FileNotFoundException::class.java) { read(issued.getValue(file)) }
                report("blocked_code=$code")
            }
            val visible = before.filterKeys { name -> controls.any { it.name == name } }
            assertEquals(visible, children())
            val pageOne = children(offset = 0, limit = 1)
            val pageTwo = children(offset = 1, limit = 1)
            assertEquals(1, pageOne.size)
            assertEquals(1, pageTwo.size)
            assertEquals(visible, pageOne + pageTwo)
            assertTrue(children(offset = 2, limit = 1).isEmpty())
            for (file in controls) {
                assertEquals(issued.getValue(file), ReadOnlyDocuments.uri(app, file, roots))
                assertArrayEquals(file.readBytes(), read(issued.getValue(file)))
            }
            report("stage=queue")
            for ((file, code) in states) {
                val denied = execute(Command.Files(Op.SIZE, listOf(selections.getValue(file))))
                assertTrue(denied.failed)
                assertNull(denied.size)
                assertNull(denied.location)
                checkUnchanged(file)
                report("size_blocked_code=$code")
            }
            val source = states.entries.single { it.value == 5 }.key
            val selected = selections.getValue(source)
            val copy = Command.Files(Op.COPY, listOf(selected), destination = destination)
            val output = File(destination, source.name)
            val denied = execute(copy)
            app.sync.cancel()
            assertTrue(denied.failed)
            assertNull(denied.location)
            assertTrue(Files.notExists(output.toPath(), NOFOLLOW_LINKS))
            assertTrue(requireNotNull(destination.list()).isEmpty())
            checkUnchanged(source)
            report("stage=release")
            // Reacquire the real writer gate after the failed command. The isolated runner
            // has no user session or concurrent indexing tasks; cancel only derived refreshes.
            app.sync.edit(linkedSetOf()) {
                observe(states.keys.map { selections.getValue(it) }, states.keys.associate { it.path to released })
            }
            app.sync.cancel()
            report("stage=release_grants")
            for ((file, code) in states) {
                checkUnchanged(file)
                val ready = requireNotNull(index.get(file.path))
                assertFalse(ready.pending)
                assertFalse(ready.hidden)
                assertEquals(issued.getValue(file), ReadOnlyDocuments.uri(app, file, roots))
                assertArrayEquals(file.readBytes(), read(issued.getValue(file)))
                report("released_code=$code")
            }
            assertEquals(before, children())
            verifySearch(input, emptyList())
            report("stage=release_size")
            val measured = execute(Command.Files(Op.SIZE, listOf(selected)))
            assertFalse(measured.failed)
            assertEquals(selected.size, requireNotNull(measured.size))
            report("stage=release_copy")
            val copied = execute(copy)
            assertFalse(copied.failed)
            assertEquals(output, copied.location)
            claim(output)
            payloads[output] = payloads.getValue(source)
            assertArrayEquals(source.readBytes(), output.readBytes())
            // OperationQueue publishes this output itself. Do not mask a missing callback
            // with a second notification from the test harness.
            report("stage=copy_publication")
            withTimeout(20_000) {
                while (catalog.snapshot(volume, destination).lifecycle[output.name] != released) delay(120)
            }
            checkPayload(output)
            input.forEach(::checkPayload)
            report("ready=8 denied=6 pages=2 copied=1 copy_published=1")
        }

        suspend fun clean() {
            app.sync.cancel()
            var uncertain = 0
            for ((file, expected) in created.entries.toList().asReversed()) {
                try {
                    if (expected.directory) checkUnchanged(file) else checkPayload(file)
                    Files.delete(file.toPath())
                } catch (error: Exception) {
                    report("cleanup_retained=${role(file)} reason=${error.javaClass.simpleName}")
                    uncertain++
                }
            }
            if (::suite.isInitialized && Files.notExists(suite.toPath(), NOFOLLOW_LINKS)) {
                index.forget(suite.path)
            }
            report("cleanup_uncertain=$uncertain")
            assertEquals(0, uncertain)
        }
    }
}
