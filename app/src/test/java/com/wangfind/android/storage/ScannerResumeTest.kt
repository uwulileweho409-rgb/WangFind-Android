package com.wangfind.android.storage

import android.app.Application
import android.content.Context
import android.database.MatrixCursor
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.index.FileIndex
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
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

/** Native SQLite and real synthetic paths; control device tokens rather than relying on emulator timing. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ScannerResumeTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val indexName = "resume-${UUID.randomUUID()}.db"
    private val bookName = "checks-${UUID.randomUUID()}.db"
    private lateinit var index: FileIndex
    private lateinit var book: DirectoryBook
    private lateinit var volume: Volume
    private lateinit var scanner: Scanner
    private val download get() = File(volume.dir, "Download")
    private var epoch: String? = "boot1:generation5:media1"
    private var proof: String? = "device:inode:change:modified"
    private val folderProofs = HashMap<File, String>()
    private var providerGeneration: MediaGeneration? = null
    private var generationProbeOverride: (() -> MediaGeneration?)? = null
    private var generationParent = "Download/"
    private var deniedFile: File? = null
    private var recentMedia = false
    private var providerFailure = ""
    private var now = 10_000L
    private var reads = 0
    private var advanceClock = false
    private val progress = mutableListOf<String>()

    private suspend fun open() {
        index = FileIndex(context, indexName)
        index.setRoots(setOf(volume.root))
        book = DirectoryBook(context, bookName)
        val catalog = MediaCatalog({ generationProbeOverride?.invoke() ?: providerGeneration }) { _, columns, _, _ ->
            if (columns.size == 1 && providerFailure == "denied") throw SecurityException()
            if (columns.size == 1 && providerFailure == "null") null else MatrixCursor(columns).also { cursor ->
                if ("generation_added" in columns) {
                    providerGeneration?.let { generation ->
                        cursor.addRow(arrayOf<Any?>(1L, generationParent, generation.value, generation.value))
                    }
                }
                if (recentMedia && columns.size == 1) cursor.addRow(arrayOf<Any?>("Download/"))
                if (columns.size == 1 && providerFailure == "overflow") {
                    repeat(2049) { cursor.addRow(arrayOf<Any?>("Other/")) }
                }
            }
        }
        scanner = Scanner(index, book, catalog, UserOptions(context), readFacts = { file ->
            if (file == deniedFile) throw SecurityException("synthetic denied read")
            if (file.parentFile == download) {
                reads++
                if (advanceClock) now += 2
            }
            val a = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
            Facts(a.isDirectory, a.size(), a.lastModifiedTime().toMillis(), a.fileKey().toString())
        }, elapsed = { now }, mediaEpoch = { epoch }, folderProof = { folderProofs[it] ?: proof }, stillGranted = { true })
    }

    @Before fun prepare() = runBlocking {
        val dir = Files.createTempDirectory(context.cacheDir.toPath(), "hot-").toRealPath().toFile()
        volume = Volume(dir, "测试", "external_primary")
        check(download.mkdir())
        repeat(200) { check(File(download, "$it.txt").createNewFile()) }
        open()
    }

    @After fun close() {
        if (::index.isInitialized) index.close()
        if (::book.isInitialized) book.close()
        context.deleteDatabase(indexName)
        context.deleteDatabase(bookName)
        if (::volume.isInitialized && volume.dir.parentFile == context.cacheDir.canonicalFile &&
            volume.dir.name.startsWith("hot-")) check(volume.dir.deleteRecursively())
    }

    private suspend fun scan(request: Request = Request(Scope.FOREGROUND)): ScanOutcome {
        reads = 0
        progress.clear()
        return scanner.scan(listOf(volume), request, { progress.add(it.detail) }, {})
    }

    @Test fun coldResumeKeepsDeepAuditButDoesNotRenewCleanDownloadProof() = runBlocking<Unit> {
        val deep = File(volume.dir, "Folder/Sub/Deep")
        check(deep.mkdirs())
        scan(Request(Scope.VERIFY))
        assertEquals(200, reads)
        index.close()
        book.close()
        val stamp = deep.lastModified()
        val added = File(deep, "offline.pdf").apply { writeText("data") }
        check(deep.setLastModified(stamp + 5000))
        now += 90_000L
        open()
        val retry = scan(Request(Scope.FOREGROUND, auditCheckpoints = true)).retry
        assertEquals(0, reads)
        assertTrue(deep in retry)
        assertNotNull(index.get(added.path))
        now += 31_000L
        scan()
        assertEquals(200, reads)
        assertFalse(checkNotNull(index.get(added.path)).pending)
    }

    @Test fun eventsMediaVerifyAndRefreshBypassTheFastPath() = runBlocking<Unit> {
        scan(Request(Scope.VERIFY))
        scan()
        assertEquals(0, reads)
        recentMedia = true
        scan()
        assertEquals(200, reads)
        recentMedia = false
        for (request in listOf(Request(Scope.FOREGROUND, setOf(download)),
            Request(Scope.FOREGROUND, media = true), Request(Scope.VERIFY), Request(Scope.REFRESH))) {
            scan(request)
            assertEquals(200, reads)
        }
    }

    @Test fun unreliableOrChangedEvidenceForcesARealListingEvenWithRestoredMtime() = runBlocking<Unit> {
        scan(Request(Scope.VERIFY))
        epoch = "boot1:generation6:media1"
        scan()
        assertEquals(200, reads)
        val stamp = download.lastModified()
        val added = File(download, "added.txt").apply { writeText("new") }
        check(download.setLastModified(stamp))
        proof = "new-change-time"
        scan()
        assertEquals(201, reads)
        assertTrue(checkNotNull(index.get(added.path)).pending)
        now += 1500
        scan()
        assertFalse(checkNotNull(index.get(added.path)).pending)
        proof = null
        scan()
        assertEquals(201, reads)
        proof = "new-change-time"
        scan()
        assertEquals(201, reads)
        epoch = null
        scan()
        assertEquals(201, reads)
    }

    @Test fun pendingChildrenAndChangedSubdirectoriesCannotBeSkipped() = runBlocking<Unit> {
        val sub = File(download, "private-folder").also { check(it.mkdir()) }
        val deepDraft = File(sub, "draft.part").apply { writeText("partial") }
        scan(Request(Scope.VERIFY))
        assertTrue(checkNotNull(index.get(deepDraft.path)).pending)
        scan()
        // A pending descendant must not require rescanning unrelated siblings in its parent.
        assertEquals(0, reads)
        val stamp = sub.lastModified()
        val added = File(sub, "new.pdf").apply { writeText("pdf") }
        check(sub.setLastModified(stamp + 5000))
        scan()
        assertTrue(checkNotNull(index.get(added.path)).pending)
        now += 1500
        scan()
        assertFalse(checkNotNull(index.get(added.path)).pending)
        val draft = File(download, "draft.crdownload").apply { writeText("partial") }
        scan(Request(Scope.REFRESH))
        assertTrue(checkNotNull(index.get(draft.path)).pending)
        scan()
        assertEquals(202, reads)
    }

    @Test fun largeFolderUpdatesProgressWithinItsFirstDirectory() = runBlocking<Unit> {
        advanceClock = true
        scan(Request(Scope.VERIFY))
        assertTrue(progress.any { "已检查 192 项" in it })
    }

    @Test fun deniedMissingAndTruncatedMediaReadsDefeatReuse() = runBlocking<Unit> {
        scan(Request(Scope.VERIFY))
        for (failure in listOf("denied", "null", "overflow")) {
            providerFailure = failure
            scan()
            assertEquals(200, reads)
            providerFailure = ""
            scan()
            assertEquals(200, reads)
            scan()
            assertEquals(0, reads)
        }
    }

    @Test fun shallowRefreshCannotBootstrapAnUnreadyVolume() = runBlocking<Unit> {
        val archive = File(volume.dir, "QuarkArchive").apply { check(mkdir()) }
        repeat(14) { check(File(archive, "$it.txt").createNewFile()) }
        val request = Request(directories = setOf(archive), shallow = true)
        assertFalse(index.isReady(volume.root))
        val outcome = scan(request)
        assertEquals(0L, outcome.files)
        assertEquals(0, reads)
        assertFalse(index.isReady(volume.root))
        scan(Request(Scope.VERIFY))
        assertTrue(index.isReady(volume.root))
        assertEquals(200, reads)
        assertEquals(14L, scan(request).files)
        assertEquals(0, reads)
    }

    @Test fun excludedGenerationPageSchedulesFollowupWhenProviderAdvancesDuringRead() = runBlocking<Unit> {
        providerGeneration = MediaGeneration("db", 5L)
        scan(Request(Scope.VERIFY))
        assertEquals(5L, UserOptions(context).mediaCursor(volume.root)?.completed)
        providerGeneration = MediaGeneration("db", 6L)
        generationParent = ".wangfind-trash/"
        var probes = 0
        generationProbeOverride = { MediaGeneration("db", if (++probes == 1) 6L else 7L) }
        val result = scan(Request(media = true))
        // No authorized parent and no pending lifecycle row: the fast path
        // may publish generation 6, but must not lose the new generation 7.
        assertEquals(0, result.directoriesEnumerated)
        assertEquals(0L, result.entriesEnumerated)
        assertEquals(6L, UserOptions(context).mediaCursor(volume.root)?.completed)
        assertTrue(result.mediaPending)
    }

    @Test fun generationCursorAdvancesOnlyAfterSuccessfulFilesystemCommit() = runBlocking<Unit> {
        providerGeneration = MediaGeneration("db", 5L)
        scan(Request(Scope.VERIFY))
        assertEquals(5L, UserOptions(context).mediaCursor(volume.root)?.completed)
        val file = File(download, "new-generation.pdf").apply { writeText("data") }
        providerGeneration = MediaGeneration("db", 6L)
        deniedFile = file
        val incomplete = scan(Request(Scope.FOREGROUND, media = true))
        assertTrue(incomplete.skipped > 0)
        assertEquals(5L, UserOptions(context).mediaCursor(volume.root)?.completed)
        deniedFile = null
        scan(Request(Scope.FOREGROUND, media = true))
        assertEquals(6L, UserOptions(context).mediaCursor(volume.root)?.completed)
        assertNotNull(index.get(file.path))
    }

    @Test fun offlineDirectoryProofDetectsSameMtimeMutationWithoutTraversingUnrelatedSubtree() = runBlocking<Unit> {
        val deep = File(volume.dir, "Private/Sub/Deep").apply { check(mkdirs()) }
        folderProofs[deep] = "original-inode:ctime:mtime"
        scan(Request(Scope.VERIFY))
        val checkpoint = book.page(volume.root, "").first { it.path == deep.path }
        assertEquals(folderProofs[deep], checkpoint.proof)
        val stamp = deep.lastModified()
        val file = File(deep, "offline.pdf").apply { writeText("new content") }
        check(deep.setLastModified(stamp))
        folderProofs[deep] = "same-inode:new-ctime:same-mtime"
        scan(Request(Scope.FOREGROUND, auditCheckpoints = true))
        assertNotNull(index.get(file.path))
        assertEquals(0, reads)
    }

    @Test fun localArchiveReadMeasuresOnlyItsDirectChildrenAndRepairsRestoredMtime() = runBlocking<Unit> {
        val archive = File(volume.dir, "QuarkArchive").apply { check(mkdir()) }
        val nested = File(archive, "nested").apply { check(mkdir()) }
        repeat(96) { check(File(nested, "$it.deep").createNewFile()) }
        val children = List(13) { File(archive, "$it.pdf").apply { check(createNewFile()) } }
        scan(Request(Scope.VERIFY))
        val stamp = archive.lastModified()
        check(children.first().delete())
        check(archive.setLastModified(stamp))
        val local = scan(Request(directories = setOf(archive), shallow = true))
        assertEquals(1, local.directoriesEnumerated)
        assertEquals(13L, local.entriesEnumerated)
        assertEquals(13L, local.files)
        assertEquals(0, reads) // The unrelated (200-item) Download was not enumerated.
        assertNull(index.get(children.first().path))
        assertNotNull(index.get(File(nested, "0.deep").path))
    }

    @Test fun shallowRefreshRemovesStaleRowsButLeavesNewAndChangedChildrenForTheNextPass() = runBlocking<Unit> {
        val oldFolder = File(volume.dir, "Library/Branch/Known").apply { check(mkdirs()) }
        val parent = checkNotNull(oldFolder.parentFile)
        val old = File(parent, "stale.pdf").apply { writeText("old") }
        scan(Request(Scope.VERIFY))
        assertNotNull(index.get(old.path))
        check(old.delete())
        val saved = oldFolder.lastModified()
        val first = File(oldFolder, "a.txt").apply { writeText("first") }
        check(oldFolder.setLastModified(saved + 5_000))
        val newFolder = File(parent, "New").apply { check(mkdir()) }
        val second = File(newFolder, "b.txt").apply { writeText("second") }
        val refreshed = scan(Request(directories = setOf(parent), shallow = true))
        assertEquals(2L, refreshed.files)
        assertNull(index.get(old.path))
        assertNotNull(index.get(newFolder.path))
        assertNull(index.get(first.path))
        assertNull(index.get(second.path))
        assertTrue(book.unconfirmed(volume.root).containsAll(listOf(oldFolder, newFolder)))
        scan()
        assertNotNull(index.get(first.path))
        assertNotNull(index.get(second.path))
    }
}
