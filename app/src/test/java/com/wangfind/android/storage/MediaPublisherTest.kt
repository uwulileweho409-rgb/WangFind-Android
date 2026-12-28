package com.wangfind.android.storage

import android.app.Application
import android.content.ContentResolver
import android.database.MatrixCursor
import android.provider.MediaStore
import com.wangfind.android.ops.FileOps
import com.wangfind.android.ops.stat
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
class MediaPublisherTest {
    @get:Rule val temp = TemporaryFolder()
    private val root by lazy { temp.newFolder("volume").canonicalFile }
    private val volume get() = Volume(root, "Synthetic", "external_primary")
    private val owner = "com.wangfind.android"
    private val empty: MediaQuery = { _, columns, _, _ -> MatrixCursor(columns) }

    private fun file(name: String) = File(root, name).also {
        Files.createDirectories(requireNotNull(it.parentFile).toPath())
        it.writeText("synthetic")
    }

    private fun MediaPublisher.offer(file: File) = published(file, file.toPath().stat(), listOf(volume))

    private fun exercise(block: suspend (CoroutineScope) -> Unit) = runBlocking {
        val job = SupervisorJob()
        try {
            withTimeout(15_000) { block(CoroutineScope(coroutineContext + job)) }
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test fun onlyOwnerPendingRowsAreEligibleAndQueryIsRestrictedToSelectedPaths() = runBlocking {
        val rootFile = file("root.txt")
        val files = listOf("own.pdf", "other.pdf", "unknown.pdf", "trash.pdf", "ambiguous.pdf",
            "null.pdf", "a%'_b.pdf").map { file("Download/$it") } + rootFile
        lateinit var cursor: MatrixCursor
        val policy = PublicationPolicy(owner) { uri, columns, args, _ ->
            assertEquals(MediaStore.Files.getContentUri(volume.mediaName), uri)
            val sql = requireNotNull(args.getString(ContentResolver.QUERY_ARG_SQL_SELECTION))
            val values = requireNotNull(args.getStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS))
            assertEquals(listOf("Download/") + files.map { it.name }, values.toList())
            assertEquals(values.size, sql.count { it == '?' })
            assertFalse("a%'_b.pdf" in sql || "Download/" in sql)
            assertEquals(MediaStore.MATCH_INCLUDE, args.getInt(MediaStore.QUERY_ARG_MATCH_PENDING))
            assertEquals(MediaStore.MATCH_INCLUDE, args.getInt(MediaStore.QUERY_ARG_MATCH_TRASHED))
            cursor = MatrixCursor(columns).apply {
                addRow(arrayOf<Any?>("Download/", "own.pdf", 1, owner, 0))
                addRow(arrayOf<Any?>("Download/", "other.pdf", 1, "other", 0))
                addRow(arrayOf<Any?>("Download/", "unknown.pdf", 1, null, 0))
                addRow(arrayOf<Any?>("Download/", "trash.pdf", 0, owner, 1))
                addRow(arrayOf<Any?>("Download/", "ambiguous.pdf", 0, owner, 0))
                addRow(arrayOf<Any?>("Download/", "AMBIGUOUS.PDF", 1, "other", 0))
                addRow(arrayOf<Any?>("Download/", "null.pdf", null, owner, 0))
                addRow(arrayOf<Any?>(null, "root.txt", 0, "other", 0))
            }
            cursor
        }
        assertEquals(setOf(files.first(), files[6], rootFile), policy.allowed(volume, files))
        assertTrue(cursor.isClosed)
    }

    @Test fun providerErrorsMissingColumnsAndOutOfScopeRowsDoNotAuthorizeAScan() = runBlocking {
        val files = listOf(file("test.txt"))
        val queries: List<MediaQuery> = listOf(
            { _, _, _, _ -> null },
            { _, _, _, _ -> throw SecurityException() },
            { _, _, _, _ -> MatrixCursor(arrayOf("_display_name")) },
            { _, columns, _, _ -> MatrixCursor(columns).apply {
                addRow(arrayOf<Any?>("Download/", "unexpected.pdf", 0, owner, 0))
            } }
        )
        for (query in queries) assertTrue(PublicationPolicy(owner, query).allowed(volume, files).isEmpty())
    }

    @Test fun cancellingAQuerySignalsTheProvider() = runBlocking {
        val entered = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val files = listOf(file("user.txt"))
        val policy = PublicationPolicy(owner) { _, _, _, signal ->
            signal.setOnCancelListener { cancelled.countDown() }
            entered.countDown()
            cancelled.await(4, TimeUnit.SECONDS)
            null
        }
        val worker = launch(Dispatchers.IO) { policy.allowed(volume, files) }
        assertTrue(entered.await(3, TimeUnit.SECONDS))
        worker.cancel()
        assertTrue(cancelled.await(2, TimeUnit.SECONDS))
        worker.join()
        assertTrue(worker.isCancelled)
    }

    @Test fun onlyCommittedRegularVisibleFilesSurviveCoalescingAndBoundaryChecks() = exercise { scope ->
        val scans = mutableListOf<List<String>>()
        val response = CompletableDeferred<Set<File>>()
        val publisher = MediaPublisher(scope, { listOf(volume) }, PublicationPolicy(owner, empty),
            { paths, done -> scans.add(paths); paths.forEach(done) }, interval = 1,
            settled = { response.complete(it) })
        val visible = file("Download/visible.pdf")
        val second = file("Android/media/test/renamed.zip")
        file("private/.nomedia")
        val alias = Files.createSymbolicLink(root.toPath().resolve("alias"), visible.toPath()).toFile()
        val outside = temp.newFile("outsider")
        publisher.published(alias, visible.toPath().stat(), listOf(volume))
        publisher.offer(outside)
        publisher.offer(root)
        publisher.offer(requireNotNull(visible.parentFile))
        listOf("Download/incomplete.crdownload", "Download/.hidden", "Android/data/p/secret",
            "Android/obb/p/secret", ".wangfind-trash/slot/data", ".wangfind-work-new/output",
            "private/folder/inside.pdf", "cache/write").forEach { publisher.offer(file(it)) }
        repeat(20) { publisher.offer(visible) }
        publisher.offer(second)
        assertEquals(setOf(visible.parentFile, second.parentFile), response.await())
        assertEquals(listOf(listOf(visible.path, second.path)), scans)
    }

    @Test fun mountRevocationAndEqualMetadataReplacementDuringProviderReadSuppressStaleRequests() = exercise { scope ->
        val a = file("first.pdf")
        val b = file("second.pdf")
        val c = file("keep.pdf")
        val seen = mutableListOf<String>()
        val finished = CompletableDeferred<Unit>()
        var roots = listOf(volume)
        var queries = 0
        val changed = CompletableDeferred<Unit>()
        val policy = PublicationPolicy(owner) { _, names, _, _ ->
            if (++queries == 1) {
                roots = emptyList()
            } else {
                val stamp = Files.getLastModifiedTime(b.toPath())
                Files.move(b.toPath(), root.toPath().resolve("saved"))
                file("second.pdf")
                Files.setLastModifiedTime(b.toPath(), stamp)
            }
            MatrixCursor(names)
        }
        val publisher = MediaPublisher(scope, { roots.also { if (it.isEmpty()) changed.complete(Unit) } }, policy,
            { paths, done -> seen.addAll(paths); paths.forEach(done) }, interval = 1,
            settled = { finished.complete(Unit) })
        publisher.offer(a)
        changed.await()
        roots = listOf(volume)
        publisher.offer(b)
        publisher.offer(c)
        finished.await()
        assertEquals(listOf(c.path), seen)
    }

    @Test fun regrantDuringProviderApprovalDoesNotResumeAnOldScan() = exercise { scope ->
        val blocked = file("before-grant.pdf")
        val added = file("after-grant.pdf")
        val oldReads = CompletableDeferred<Unit>()
        val changed = CountDownLatch(1)
        val details = mutableListOf<String>()
        val finished = CompletableDeferred<Unit>()
        val gate = PublicationPolicy(owner) { _, names, _, _ ->
            oldReads.complete(Unit)
            if (!changed.await(5, TimeUnit.SECONDS)) error("test did not release provider")
            MatrixCursor(names)
        }
        val publisher = MediaPublisher(CoroutineScope(scope.coroutineContext + Dispatchers.IO), { listOf(volume) }, gate,
            { paths, done -> details.addAll(paths); paths.forEach(done) },
            interval = 1, settled = { finished.complete(Unit) })
        val expired = publisher.access
        publisher.offer(blocked)
        oldReads.await()
        publisher.invalidateAccess()
        publisher.published(blocked, blocked.toPath().stat(), listOf(volume), expired)
        publisher.offer(added)
        changed.countDown()
        finished.await()
        assertEquals(listOf(added.path), details)
    }

    @Test fun anOldMediaCallbackMayFinishButCannotRefreshTheRegrantedView() = exercise { scope ->
        val first = file("old/external.pdf")
        val next = file("new/local.pdf")
        val started = CompletableDeferred<() -> Unit>()
        val settled = Channel<Set<File>>(Channel.UNLIMITED)
        val publisher = MediaPublisher(scope, { listOf(volume) }, PublicationPolicy(owner, empty),
            { paths, done ->
                if (first.path in paths) started.complete { paths.forEach(done) }
                else paths.forEach(done)
            }, interval = 1, settled = { settled.trySend(it) })
        publisher.offer(first)
        val callback = started.await()
        publisher.invalidateAccess()
        publisher.offer(next)
        callback()
        assertEquals(setOf(next.parentFile), settled.receive())
    }

    @Test fun boundedQueuePreservesTheNewestProofForRepeatedNamesAndLimitsProviderBatches() = exercise { scope ->
        val scans = mutableListOf<List<String>>()
        val events = Channel<Unit>(Channel.UNLIMITED)
        val publisher = MediaPublisher(scope, { listOf(volume) }, PublicationPolicy(owner, empty),
            { files, done -> scans.add(files); files.forEach(done) }, interval = 1,
            settled = { events.trySend(Unit) })
        val candidates = List(MediaPublisher.CAPACITY + 9) { i -> file("item-$i.txt") }
        candidates.forEach { publisher.offer(it) }
        val first = candidates.first()
        Files.move(first.toPath(), root.toPath().resolve("before"))
        publisher.offer(file(first.name))
        repeat((MediaPublisher.CAPACITY + PublicationPolicy.MAX_BATCH - 1) / PublicationPolicy.MAX_BATCH) {
            events.receive()
        }
        assertEquals(candidates.take(MediaPublisher.CAPACITY).map { it.path }, scans.flatten())
        assertTrue(scans.all { it.size in 1..PublicationPolicy.MAX_BATCH })
    }

    @Test fun scannerExceptionsAndMissingCallbacksDoNotRetryOrBlockTheNextFile() = exercise { scope ->
        val scans = mutableListOf<String>()
        val failed = CompletableDeferred<Unit>()
        val events = Channel<Unit>(Channel.UNLIMITED)
        val publisher = MediaPublisher(scope, { listOf(volume) }, PublicationPolicy(owner, empty),
            { paths, done ->
                scans.addAll(paths)
                when (scans.size) {
                    1 -> { failed.complete(Unit); throw SecurityException() }
                    2 -> done("unexpected")
                    else -> paths.forEach(done)
                }
            }, interval = 1, timeout = 100, settled = { events.trySend(Unit) })
        val files = listOf(file("one"), file("two"), file("three"))
        publisher.offer(files[0])
        failed.await()
        publisher.offer(files[1])
        events.receive()
        publisher.offer(files[2])
        events.receive()
        assertEquals(files.map { it.path }, scans)
    }

    @Test fun fileOpsAndMediaCatalogOnlyReleaseTheCommittedOwnerFile() = exercise { scope ->
        val folder = File(root, "Download").apply { assertTrue(mkdir()) }
        val other = file("Download/foreign.pdf")
        val closed = mutableSetOf<String>()
        val observed = CompletableDeferred<Set<File>>()
        val policy = PublicationPolicy(owner) { _, names, _, _ ->
            MatrixCursor(names).apply {
                addRow(arrayOf<Any?>("Download/", "own.pdf", 1, owner, 0))
                addRow(arrayOf<Any?>("Download/", other.name, 1, "other", 0))
            }
        }
        val publisher = MediaPublisher(scope, { listOf(volume) }, policy,
            { paths, done -> closed.addAll(paths); paths.forEach(done) }, interval = 1,
            settled = { observed.complete(it) })
        val client = FileOps(listOf(root), temp.newFolder("receipts")).onPublished { file, attrs ->
            publisher.published(file, attrs, listOf(volume))
        }
        val created = client.importStream("synthetic".byteInputStream(), folder, "own.pdf")
        publisher.offer(other)
        assertEquals(setOf(folder), observed.await())
        assertEquals(setOf(created.path), closed)
        val rows = MediaCatalog { _, names, _, _ ->
            MatrixCursor(names).apply {
                for (file in listOf(created, other)) {
                    addRow(arrayOf<Any?>(file.name, 100L, "application/pdf",
                        if (file == other) "other" else owner, if (file.path in closed) 0 else 1, 0))
                }
            }
        }.directory(volume, folder)
        assertFalse(rows.getValue(created.name).pending)
        assertTrue(rows.getValue(other.name).pending)
        assertTrue(created.isFile && other.isFile)
    }
}
