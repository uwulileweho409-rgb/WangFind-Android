package com.wangfind.android.storage

import android.app.Application
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.index.FileIndex
import com.wangfind.android.index.PrefixDatabaseCall
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Sort
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.ReflectorObject
import org.robolectric.annotation.SQLiteMode

/** Change the rules after the real cursor has acquired the first page. */
@Implements(SQLiteDatabase::class)
class BrowseSnapshotDatabase {
    @field:ReflectorObject private lateinit var database: PrefixDatabaseCall

    @Implementation
    protected fun rawQuery(sql: String, args: Array<String>?, signal: CancellationSignal?): Cursor {
        val cursor = database.rawQuery(sql, args, signal)
        val hook = onPage
        if (hook != null && signal != null && " AND parent=?" in sql && "ORDER BY dir DESC," in sql) {
            try {
                cursor.count
                hook()
            } catch (error: Throwable) {
                cursor.close()
                throw error
            }
        }
        return cursor
    }

    companion object {
        @Volatile internal var onPage: (() -> Unit)? = null
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class BrowserRecoveryTest {
    @get:Rule val temp = TemporaryFolder()
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val name = "browser-" + UUID.randomUUID() + ".db"
    private lateinit var volume: Volume
    private val root get() = volume.dir
    private val roots get() = listOf(volume)
    private lateinit var index: FileIndex
    private lateinit var browser: Browser
    private lateinit var book: DirectoryBook
    private val bookName = "browse-checkpoints-" + UUID.randomUUID() + ".db"

    @Before fun prepare() = runBlocking {
        volume = Volume(temp.newFolder("authorized").canonicalFile, "Internal", "external_primary")
        index = FileIndex(context, name)
        index.setRoots(setOf(volume.root))
        browser = Browser(index)
        book = DirectoryBook(context, bookName)
    }

    @After fun cleanup() {
        if (::index.isInitialized) index.close()
        if (::book.isInitialized) book.close()
        context.deleteDatabase(name)
        context.deleteDatabase(bookName)
    }

    private fun file(relative: String, text: String = "synthetic") =
        File(root, relative).apply {
            Files.createDirectories(parentFile!!.toPath())
            writeText(text)
        }

    private fun entry(file: File): Entry {
        val facts = requireNotNull(Boundaries.stat(file))
        val ext = FileFacts.extension(file.name)
        // The test fixture itself lives under the host's /tmp. Restrict hidden flags
        // here to the names INSIDE the synthetic volume, just as on a phone.
        return Entry(
            file.path, file.name, facts.directory, if (facts.directory) 0 else facts.bytes, facts.modified,
            mime = FileFacts.mime(file.name), ext = ext, kind = FileFacts.kind(ext), root = volume.root,
            identity = facts.identity, hidden = file.name.startsWith('.'), pending = FileFacts.temporary(file.name)
        )
    }

    private suspend fun baseline(entries: List<Entry>) {
        val scan = index.begin(volume.root, true)
        index.upsert(scan, entries)
        index.finishDirectory(scan, volume.root)
        index.finish(scan, true)
        assertTrue(index.isReady(volume.root))
    }

    @Test fun deletedChildIsNotRedisplayedEvenWhenTheParentTimestampIsRestored() = runBlocking<Unit> {
        val directory = File(root, "QuarkArchive").apply { mkdir() }
        val files = (0..13).map { file("QuarkArchive/item-${it.toString().padStart(2, '0')}.txt") }
        baseline(files.map(::entry))
        val stamp = directory.lastModified()
        book.stage(volume.root, directory, stamp, System.currentTimeMillis(), 13L)
        book.commit(volume.root, 13L)
        val client = Browser(index, book)
        assertTrue(files.first().delete())
        assertTrue(directory.setLastModified(stamp))
        assertTrue(book.current(volume.root, directory, stamp))
        assertNotNull(index.get(files.first().path))
        assertEquals(files.drop(1).take(10).map { it.path },
            client.displayPage(directory, roots, Sort.NAME, false, 10, 0).map { it.path })
        assertEquals(files.drop(1).map { it.path },
            client.displayPage(directory, roots, Sort.NAME, false, 73, 0, forceLive = true).map { it.path })
        // A UI lookup must not write to the index. Only the scanner commits removals.
        assertNotNull(index.get(files.first().path))
    }

    @Test fun readyButEmptyCheckpointCannotHideNewDirectMembership() = runBlocking<Unit> {
        // This mtime was observed while the folder was empty and restored by an
        // external writer. A committed timestamp is not a membership proof.
        val directory = File(root, "empty").apply { mkdir() }
        baseline(emptyList())
        val stamp = directory.lastModified()
        book.stage(volume.root, directory, stamp, System.currentTimeMillis(), 71L)
        book.commit(volume.root, 71L)
        val fresh = file("empty/brand-new.pdf")
        assertTrue(directory.setLastModified(stamp))
        assertTrue(book.current(volume.root, directory, stamp))
        val client = Browser(index, book)
        assertTrue(client.page(directory, roots, Sort.NAME, false, 73, 0).isEmpty())
        assertEquals(listOf(fresh.path), client.displayPage(directory, roots, Sort.NAME, false, 73, 0)
            .map { it.path })
        assertNull("Viewing is not an index mutation", index.get(fresh.path))
    }

    @Test fun currentTimestampAndValidCachedRowsStillMissAQuarkArchiveCreation() = runBlocking<Unit> {
        val directory = File(root, "QuarkArchive").apply { mkdir() }
        val existing = (1..13).map { file("QuarkArchive/item-%02d.txt".format(java.util.Locale.ROOT, it)) }
        baseline(existing.map(::entry))
        val stamp = directory.lastModified()
        book.stage(volume.root, directory, stamp, System.currentTimeMillis(), 72L)
        book.commit(volume.root, 72L)
        val fresh = file("QuarkArchive/item-00.txt")
        assertTrue(directory.setLastModified(stamp))
        assertTrue(book.current(volume.root, directory, stamp))
        assertEquals(13, index.children(directory.path, Sort.NAME, 99).size)
        val client = Browser(index, book)
        // First page contains only real files, so checking only cached rows cannot detect the gap.
        assertEquals((listOf(fresh) + existing).take(5).map { it.path },
            client.displayPage(directory, roots, Sort.NAME, false, 5, 0).map { it.path })
        assertEquals((listOf(fresh) + existing).map { it.path },
            client.displayPage(directory, roots, Sort.NAME, false, 73, 0).map { it.path })
        assertNull(index.get(fresh.path))
    }

    @Test fun deletingAnEarlierChildChangesTheOffsetEvenWhenCachedPageRowsSurvived() = runBlocking<Unit> {
        val directory = File(root, "QuarkArchive").apply { mkdir() }
        val existing = (0..13).map { file("QuarkArchive/item-%02d.txt".format(java.util.Locale.ROOT, it)) }
        baseline(existing.map(::entry))
        val stamp = directory.lastModified()
        book.stage(volume.root, directory, stamp, System.currentTimeMillis(), 73L)
        book.commit(volume.root, 73L)
        assertTrue(existing.first().delete())
        assertTrue(directory.setLastModified(stamp))
        assertTrue(book.current(volume.root, directory, stamp))
        val client = Browser(index, book)
        assertEquals(existing.drop(6).take(5).map { it.path },
            client.displayPage(directory, roots, Sort.NAME, false, 5, 5).map { it.path })
        assertNotNull("A live view must not modify the index", index.get(existing.first().path))
    }

    @Test fun coldBrowseDoesNotOpenOrCreateAFileIndex() = runBlocking<Unit> {
        val scratchName = "unopened-browser-" + UUID.randomUUID() + ".db"
        val cold = FileIndex(context, scratchName)
        try {
            cold.setRoots(setOf(volume.root))
            val current = file("QuarkArchive/current.pdf")
            assertFalse(context.getDatabasePath(scratchName).exists())
            assertEquals(listOf(current.path),
                Browser(cold).displayPage(current.parentFile!!, roots, Sort.NAME, false, 73, 0).map { it.path })
            assertFalse("A file page must not create or recover the index", context.getDatabasePath(scratchName).exists())
        } finally {
            cold.close()
            context.deleteDatabase(scratchName)
        }
    }

    @Test fun nativeQuarkArchiveReadStatsOnlyFourteenDirectChildren() = runBlocking<Unit> {
        val directory = File(root, "QuarkArchive").apply { mkdir() }
        val deeper = File(directory, "archive-deep").apply { mkdir() }
        val other = File(root, "unrelated").apply { mkdir() }
        val direct = (1..13).map { file("QuarkArchive/item-${it.toString().padStart(2, '0')}.txt") }
        repeat(7189) { n ->
            val elsewhere = if (n % 2 == 0) deeper else other
            Files.createFile(File(elsewhere, "nested-$n.bin").toPath())
        }
        val statCalls = mutableListOf<String>()
        val client = Browser(index, readFacts = { path ->
            statCalls.add(path.path)
            Boundaries.stat(path)
        })
        val rows = client.displayPage(directory, roots, Sort.NAME, false, 73, 0)
        val expected = (listOf(deeper) + direct).map { it.path }
        assertEquals(expected, rows.map { it.path })
        // Two checks of the parent (identity before and after); exactly one lstat
        // of each direct child, zero of 7,189 nested/unrelated descendants.
        assertEquals(2, statCalls.count { it == directory.path })
        assertEquals(expected.toSet(), statCalls.filterNot { it == directory.path }.toSet())
        assertEquals(16, statCalls.size)
        assertFalse(context.getDatabasePath(name).exists())
    }

    @Test fun missingIndexSchemaCannotBlockVisibleDirectoryMembership() = runBlocking<Unit> {
        val file = file("QuarkArchive/present.pdf")
        baseline(listOf(entry(file)))
        index.close()
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { raw ->
            raw.execSQL("DROP TABLE files")
        }
        index = FileIndex(context, name)
        index.setRoots(setOf(volume.root))
        // Open the damaged private database first: this is not just the cold fallback.
        assertTrue(index.isReady(volume.root))
        assertTrue(runCatching { index.get(file.path) }.exceptionOrNull() is android.database.sqlite.SQLiteException)
        val visible = Browser(index, book).displayPage(file.parentFile!!, roots, Sort.NAME, false, 73, 0)
        assertEquals(file.path, visible.single().path)
        assertEquals(file.length(), visible.single().size)
        assertEquals("synthetic", file.readText())
    }

    @Test fun strictDecorationNeverLetsMetadataChangePhysicalFactsOrClaimWeakIdentity() {
        val raw = Entry("/volume/native.pdf", "native.pdf", size = 9, modified = 10, identity = "3:4",
            root = "/volume", ext = "pdf", mime = "application/pdf", kind = "文档")
        val cached = raw.copy(name = "wrong", mime = "image/png", kind = "图片",
            source = "已确认来源", seen = 100, added = 110, pending = true)
        val decorated = Browser.reconcileLive(raw, cached, strict = true)
        assertEquals(raw.name, decorated.name)
        assertEquals(raw.path, decorated.path)
        assertEquals(raw.size, decorated.size)
        assertEquals(raw.modified, decorated.modified)
        assertEquals(raw.identity, decorated.identity)
        assertEquals(raw.mime, decorated.mime)
        assertEquals(raw.kind, decorated.kind)
        assertEquals("已确认来源", decorated.source)
        assertTrue(decorated.pending)
        val unproven = raw.copy(identity = "")
        val weak = Browser.reconcileLive(unproven, cached.copy(identity = ""), strict = true)
        assertEquals("未知", weak.source)
        assertEquals(0L, weak.added)
        assertTrue(weak.pending)
        val replacement = raw.copy(identity = "3:5")
        assertEquals(replacement, Browser.reconcileLive(replacement, cached, strict = true))
        val rewritten = raw.copy(size = 17)
        assertEquals(rewritten.copy(pending = true), Browser.reconcileLive(rewritten, cached, strict = true))
    }

    @Test fun nativeNewestAndTypePaginationStayStableAcrossMetadataAvailability() = runBlocking<Unit> {
        val now = System.currentTimeMillis()
        val older = file("a.txt")
        val newer = file("b.txt")
        Files.setLastModifiedTime(older.toPath(), java.nio.file.attribute.FileTime.fromMillis(now - 20_000))
        Files.setLastModifiedTime(newer.toPath(), java.nio.file.attribute.FileTime.fromMillis(now - 10_000))
        // The host shadow may not expose an inode. Inject synthetic *distinct*
        // identities here solely to exercise the exact-match enrichment path.
        fun fixtureFacts(path: File) = Boundaries.stat(path)?.copy(identity = "fixture:${path.name}")
        baseline(listOf(entry(older).copy(identity = fixtureFacts(older)!!.identity,
            added = now - 1_000, kind = "视频", mime = "video/mp4"),
            entry(newer).copy(identity = fixtureFacts(newer)!!.identity, added = now - 5_000)))
        assertEquals(older.path, index.children(volume.root, Sort.NEWEST, 1).single().path)
        val client = Browser(index, readFacts = ::fixtureFacts)
        suspend fun list(sort: Sort) = (0..1).map { offset ->
            client.displayPage(root, roots, sort, false, 1, offset).single().path
        }
        assertEquals(listOf(newer.path, older.path), list(Sort.NEWEST))
        assertEquals(listOf(older.path, newer.path), list(Sort.TYPE))
        index.close()
        // Closed/cold metadata never changes filesystem ordering, even on the
        // next page. The prior file index is not opened by this view.
        assertEquals(listOf(newer.path, older.path), list(Sort.NEWEST))
        assertEquals(listOf(older.path, newer.path), list(Sort.TYPE))
    }

    @Test fun nativeDisplayIncludesOneOverflowSentinelWithoutChangingLegacyLimit() = runBlocking<Unit> {
        val directory = File(root, "large-selection").apply { mkdir() }
        val names = List(2002) { n -> "file-${n.toString().padStart(4, '0')}.txt" }
        names.forEach { Files.createFile(File(directory, it).toPath()) }
        val visible = browser.displayPage(directory, roots, Sort.NAME, false, Browser.MAX_DISPLAY_PAGE, 0)
        assertEquals(2001, Browser.MAX_DISPLAY_PAGE)
        assertEquals(names.take(2001), visible.map { it.name })
        assertEquals(names.take(2000),
            browser.page(directory, roots, Sort.NAME, false, Browser.MAX_DISPLAY_PAGE, 0,
                forceLive = true).map { it.name })
        assertEquals(names.take(2001),
            browser.displayPage(directory, roots, Sort.NAME, false, Int.MAX_VALUE, 0).map { it.name })
    }

    @Test fun sortedSavedPathsHaveNativeStableTiesBeforeAndAfterMetadataBecomesUnavailable() = runBlocking<Unit> {
        val sameName = listOf("Z", "A", "X", "C").map { file("$it/同名.pdf") }.onEach {
            Files.setLastModifiedTime(it.toPath(), java.nio.file.attribute.FileTime.fromMillis(1_700_000_000_000))
        }
        // Inject distinct test identities if the host shadow lacks actual inodes.
        fun fixtureFacts(path: File) = Boundaries.stat(path)?.copy(identity = "fixture:${path.path}")
        baseline(sameName.map { file ->
            entry(file).copy(identity = fixtureFacts(file)!!.identity, added = 1_710_000_000_000)
        })
        val client = Browser(index, readFacts = ::fixtureFacts)
        val paths = sameName.map { it.path }
        suspend fun verify() {
            // The default is still the exact saved preference order, not sorted names.
            assertEquals(paths, client.saved(paths, roots).map { it.path })
            for (sort in Sort.entries) {
                val pages = paths.indices.map { offset ->
                    client.saved(paths, roots, limit = 1, offset = offset, sort = sort).single().path
                }
                assertEquals(sort.name, paths.sorted(), pages)
            }
        }
        verify()
        index.close()
        verify()
    }

    @Test fun strictMimeHintOnlyDecoratesExactVersionWithUnknownNativeMime() {
        val raw = Entry("/volume/blob", "blob", identity = "3:4", modified = 10, size = 9,
            root = "/volume", mime = "application/octet-stream")
        val identified = raw.copy(mime = "image/png")
        assertEquals("image/png", Browser.reconcileLive(raw, identified, strict = true).mime)
        assertEquals("application/octet-stream",
            Browser.reconcileLive(raw, identified.copy(mime = "image/png\n"), strict = true).mime)
        assertEquals("application/octet-stream",
            Browser.reconcileLive(raw, identified.copy(identity = "3:5"), strict = true).mime)
        assertEquals("application/octet-stream",
            Browser.reconcileLive(raw, identified.copy(modified = raw.modified + 1L), strict = true).mime)
    }

    @Test fun onlyACommittedUnchangedDirectoryUsesTheIndexedPageFastPath() = runBlocking {
        // These synthetic index rows have no physical counterparts. Seeing the requested
        // high-offset slice proves the directory stream was not used as a substitute.
        val rows = (0 until 4097).map {
            val filename = it.toString().padStart(5, '0') + ".txt"
            Entry(File(root, filename).path, filename, size = 5L, modified = 1000L, root = volume.root)
        }
        baseline(rows)
        val client = Browser(index, book)
        val stamp = root.lastModified()
        assertTrue(stamp > 0L)
        book.stage(volume.root, root, stamp, System.currentTimeMillis(), 44L)
        assertTrue(client.page(root, roots, Sort.NAME, false, 20, 4090).isEmpty())
        book.commit(volume.root, 44L)
        assertEquals(rows.takeLast(7).map { it.path },
            client.page(root, roots, Sort.NAME, false, 20, 4090).map { it.path })
        assertTrue(client.page(root, roots, Sort.NAME, false, 20, 0, forceLive = true).isEmpty())
        val added = file("added.txt")
        Files.setLastModifiedTime(root.toPath(), java.nio.file.attribute.FileTime.fromMillis(stamp + 5000))
        assertEquals(added.path, client.page(root, roots, Sort.NAME, false, 20, 0).single().path)
        book.stage(volume.root, root, root.lastModified(), 0L, 45L)
        book.commit(volume.root, 45L)
        assertEquals(added.path, client.page(root, roots, Sort.NAME, false, 20, 0).single().path)
    }

    @Test fun anIgnoredChildStaysBrowsableWithACommittedPartialIndex() = runBlocking {
        val a = file("visible.txt")
        val b = file("ignored.txt")
        val options = UserOptions(context).apply { ignored = listOf(b.path) }
        baseline(listOf(entry(a)))
        book.stage(volume.root, root, root.lastModified(), System.currentTimeMillis(), 11L)
        book.commit(volume.root, 11L)
        val names = Browser(index, book, options).page(root, roots, Sort.NAME, false, 20, 0).map { it.name }
        assertEquals(listOf(b.name, a.name), names)
        assertNull(index.get(b.path))
    }

    @Test fun clearingOrReplacingRulesCannotReuseAPartialDirectoryBeforeRescan() = runBlocking {
        val known = file("visible.txt")
        val omitted = file("reopened.txt")
        val options = UserOptions(context).apply {
            ignored = listOf(omitted.path)
            recordIndexedRules(volume.root, ignored)
        }
        baseline(listOf(entry(known)))
        val stamp = root.lastModified()
        book.stage(volume.root, root, stamp, System.currentTimeMillis(), 12L)
        book.commit(volume.root, 12L)
        val client = Browser(index, book, options)
        for (rules in listOf(emptyList(), listOf(File(root, "other/excluded").path))) {
            options.ignored = rules
            assertTrue(book.current(volume.root, root, stamp))
            assertEquals(setOf(known.path, omitted.path),
                client.page(root, roots, Sort.NAME, false, 20, 0).map { it.path }.toSet())
            assertNull(index.get(omitted.path))
        }
    }

    @Test fun revertingRulesDuringAnInterruptedScanStillRequiresALivePage() = runBlocking {
        val omitted = file("reopened.txt")
        val options = UserOptions(context).apply {
            recordIndexedRules(volume.root, emptyList())
            ignored = listOf(omitted.path)
            beginRuleChange(volume.root)
        }
        baseline(listOf(entry(omitted)))
        index.forget(omitted.path)
        val stamp = root.lastModified()
        book.stage(volume.root, root, stamp, System.currentTimeMillis(), 13L)
        book.commit(volume.root, 13L)
        options.ignored = emptyList()
        assertEquals(options.indexedRules(volume.root), options.ignored)
        assertTrue(options.ruleChangeInProgress(volume.root))
        val client = Browser(index, book, UserOptions(context))
        assertEquals(omitted.path, client.page(root, roots, Sort.NAME, false, 20, 0).single().path)
        assertNull(index.get(omitted.path))
    }

    @Test fun unrelatedCommittedAbsoluteRuleKeepsTheIndexedPageUntilManualRefresh() = runBlocking {
        // As in the high-offset test, only the index contains this synthetic row.
        val row = Entry(File(root, "indexed.txt").path, "indexed.txt", size = 5L, modified = 1000L, root = volume.root)
        val options = UserOptions(context).apply {
            ignored = listOf(File(root, "other/excluded").path)
            recordIndexedRules(volume.root, ignored)
        }
        baseline(listOf(row))
        book.stage(volume.root, root, root.lastModified(), System.currentTimeMillis(), 14L)
        book.commit(volume.root, 14L)
        val client = Browser(index, book, options)
        assertEquals(row.path, client.page(root, roots, Sort.NAME, false, 20, 0).single().path)
        assertTrue(client.page(root, roots, Sort.NAME, false, 20, 0, forceLive = true).isEmpty())
    }

    @Config(shadows = [BrowseSnapshotDatabase::class])
    @Test fun recheckRulesAfterCursorFillAndDoNotPublishOrRetryTheOldPage() = runBlocking<Unit> {
        val actual = file("live.txt")
        val cached = Entry(File(root, "indexed.txt").path, "indexed.txt", modified = 1000L, root = volume.root)
        val options = UserOptions(context).apply {
            ignored = emptyList()
            recordIndexedRules(volume.root, emptyList())
        }
        baseline(listOf(cached))
        book.stage(volume.root, root, root.lastModified(), System.currentTimeMillis(), 15L)
        book.commit(volume.root, 15L)
        var reads = 0
        BrowseSnapshotDatabase.onPage = {
            reads++
            options.beginRuleChange(volume.root)
        }
        try {
            val rows = Browser(index, book, options).page(root, roots, Sort.NAME, false, 20, 0)
            assertEquals(listOf(actual.path), rows.map { it.path })
            assertEquals(1, reads)
        } finally {
            BrowseSnapshotDatabase.onPage = null
        }
    }

    @Test fun newestSortUsesKnownAddTimeBeforeTruncatingTheLivePage() = runBlocking {
        val now = System.currentTimeMillis()
        val recent = file("recent.pdf")
        val older = file("earlier.pdf")
        Files.setLastModifiedTime(recent.toPath(), java.nio.file.attribute.FileTime.fromMillis(now - 700_000))
        Files.setLastModifiedTime(older.toPath(), java.nio.file.attribute.FileTime.fromMillis(now - 500_000))
        baseline(listOf(entry(older).copy(added = now - 400_000), entry(recent).copy(added = now - 20_000)))
        assertEquals(recent.path, index.children(volume.root, Sort.NEWEST, 1).single().path)
        assertEquals(recent.path, browser.page(root, roots, Sort.NEWEST, false, 1, 0, true).single().path)
        assertEquals(older.path, browser.page(root, roots, Sort.NEWEST, false, 1, 1, true).single().path)
    }

    @Test fun emptyAndOutOfBoundsSlicesAreSafeOnDirectReads() = runBlocking {
        val only = file("value.txt")
        assertTrue(browser.page(root, roots, Sort.NAME, false, 0, 0, true).isEmpty())
        assertEquals(only.path, browser.page(root, roots, Sort.NAME, false, 1, -10, true).single().path)
        assertTrue(browser.page(root, roots, Sort.NAME, false, 50, Int.MAX_VALUE, true).isEmpty())
    }

    @Test fun aReadyVolumeCannotHideTheLaterPagesOfAnUnindexedFolder() = runBlocking {
        baseline(listOf(entry(file("indexed.pdf"))))
        val paths = (0 until 137).map { file("excluded/" + it.toString().padStart(3, '0') + ".txt") }
        val folder = requireNotNull(paths.first().parentFile)
        val all = (0..4).flatMap { page ->
            browser.page(folder, roots, Sort.NAME, false, 32, page * 32).map { it.path }
        }
        assertEquals(paths.map { it.path }, all)
        assertTrue(browser.page(folder, roots, Sort.NAME, false, 32, 137).isEmpty())
    }

    @Test fun cachedRowsAloneCannotHideExternalCreationAndRemoval() = runBlocking {
        val old = file("old.pdf")
        val retained = file("retained.pdf")
        baseline(listOf(entry(old), entry(retained)))
        Files.delete(old.toPath())
        val fresh = file("fresh.pdf")
        assertEquals(
            listOf(fresh.path, retained.path),
            browser.page(root, roots, Sort.NAME, false, 20, 0).map { it.path }
        )
    }

    @Test fun forcedLiveReadsOmitReservedAndProtectedEntriesEvenWhenShowingDotFiles() = runBlocking {
        file("Android/media/app/visible")
        file("Android/data/app/hidden")
        file("Android/Obb/app/hidden")
        file("Android/sandbox/app/hidden")
        file(".wangfind-trash/synthetic/data")
        file(".WangFind-WORK-foreign/output")
        file(".hidden")
        file("public.txt")
        suspend fun names(dir: File, hidden: Boolean) =
            browser.page(dir, roots, Sort.NAME, hidden, 99, 0, forceLive = true).map { it.name }
        assertEquals(listOf("Android", "public.txt"), names(root, false))
        assertEquals(listOf("Android", ".hidden", "public.txt"), names(root, true))
        assertEquals(listOf("media"), names(File(root, "Android"), true))
        assertTrue(runCatching { names(File(root, "Android/data"), true) }.exceptionOrNull() is SecurityException)
    }

    @Test fun savedItemsRefreshLengthEvenWhenFileIdentityAndTimeStayTheSame() = runBlocking {
        val favorite = file("favorite.pdf", "old")
        val timestamp = Files.getLastModifiedTime(favorite.toPath())
        baseline(listOf(entry(favorite)))
        favorite.writeText("replacement with another size")
        Files.setLastModifiedTime(favorite.toPath(), timestamp)
        val row = browser.saved(listOf(favorite.path), roots).single()
        assertEquals(favorite.length(), row.size)
        assertEquals(favorite, Browser.verified(row, roots))
    }

    @Test fun savedPagesFilterMissingAndHiddenPathsBeforeSortingAcrossMetadataBatches() = runBlocking {
        val visible = List(265) { n -> file("group-${n % 5}/doc-${n.toString().padStart(3, '0')}.txt", "x".repeat(n)) }
        val hidden = listOf(file(".hidden/a.txt"), file("folder/.note"))
        val paths = (hidden + visible.reversed() + visible.take(2)).map { it.path }.toMutableList()
        paths.add(70, File(root, "unavailable").path)
        suspend fun pages(sort: Sort?): List<String> = (0..3).flatMap { page ->
            browser.saved(paths, roots, showHidden = false, limit = 72, offset = page * 72, sort = sort)
                .map { it.path }
        }
        assertEquals(visible.reversed().map { it.path }, pages(null))
        assertEquals(visible.map { it.path }, pages(Sort.NAME))
        assertEquals(visible.reversed().map { it.path }, pages(Sort.SIZE))
        assertEquals(hidden.map { it.path }, browser.saved(paths, roots, showHidden = true, limit = 2).map { it.path })
        assertTrue(browser.saved(paths, roots, showHidden = false, limit = 0).isEmpty())
        assertTrue(browser.saved(paths, roots, limit = 72, offset = Int.MAX_VALUE, sort = Sort.TYPE).isEmpty())
    }

    @Test fun sameNamedFavoritesFromDifferentFoldersHaveStableBoundariesInEachExplicitSort() = runBlocking {
        val paths = listOf("Z", "A", "X", "C").map { file("$it/同名.pdf") }.onEach {
            Files.setLastModifiedTime(it.toPath(), java.nio.file.attribute.FileTime.fromMillis(1_700_000_000_000))
        }.map { it.path }
        for (sort in listOf(Sort.NAME, Sort.TYPE, Sort.SIZE, Sort.MODIFIED)) {
            val pages = paths.indices.map { offset ->
                browser.saved(paths, roots, false, 1, offset, sort).single().path
            }
            assertEquals(sort.name, paths.sorted(), pages)
        }
    }

    @Test fun favoritesAreOrderedUniqueAndCannotResurrectRemovedOrRevokedPaths() = runBlocking {
        val visible = file("report")
        val missing = file("missing")
        val other = temp.newFile("ungranted")
        val protectedItem = file("Android/data/pkg/secret")
        val reserved = file(".wangfind-trash/id/data")
        val alias = Files.createSymbolicLink(root.toPath().resolve("alias"), other.toPath()).toFile()
        baseline(listOf(entry(visible), entry(missing)))
        Files.delete(missing.toPath())
        val fresh = file("not-indexed")
        val paths = listOf(fresh, missing, reserved, alias, protectedItem, other, visible, fresh).map { it.path }
        assertEquals(listOf(fresh.path, visible.path), browser.saved(paths, roots).map { it.path })
        assertTrue(browser.saved(paths, emptyList()).isEmpty())
        index.setRoots(emptySet())
        assertTrue(browser.saved(paths, emptyList()).isEmpty())
        assertTrue(index.largestFolders().isEmpty())
        assertEquals(0L, index.stats().count)
        assertTrue(duplicates(index, emptyList()).isEmpty())
        assertTrue(runCatching {
            browser.page(root, emptyList(), Sort.NAME, false, 20, 0)
        }.exceptionOrNull() is SecurityException)
        assertTrue(visible.isFile && fresh.isFile)
        assertEquals(0L, other.length())
    }

    @Test fun duplicateComparisonRejectsEqualSizeDifferencesAndIsolatesVanishedSymlinks() = runBlocking {
        val data = ByteArray(300_019) { (it * 31).toByte() }
        fun binary(name: String) = file(name).apply { writeBytes(data) }
        val a = binary("a.pdf")
        val b = binary("nested/b.pdf")
        val different = binary("different.pdf")
        val changed = data.copyOf().apply { this[lastIndex] = 97 }
        different.writeBytes(changed)
        val alias = binary("stale-entry.pdf")
        val hidden = binary(".hidden.pdf")
        val pending = binary("ignored.crdownload")
        val empty = listOf(file("empty-a", ""), file("empty-b", ""))
        baseline((listOf(a, b, different, alias, hidden, pending) + empty).map(::entry))
        Files.delete(alias.toPath())
        Files.createSymbolicLink(alias.toPath(), a.toPath())
        val result = duplicates(index, roots)
        assertEquals(setOf(a.path, b.path), result.map { it.path }.toSet())
        assertEquals(2, result.size)
        assertEquals(1, result.map { it.evidence }.distinct().size)
        assertArrayEquals(changed, different.readBytes())
        assertTrue(Files.isSymbolicLink(alias.toPath()))
        Files.delete(alias.toPath())
    }

    @Test fun aHardLinkIsNotASecondCopyOfTheSamePhysicalFile() = runBlocking {
        val first = file("one.bin")
        val linked = Files.createLink(root.toPath().resolve("two.bin"), first.toPath()).toFile()
        assertTrue(Files.isSameFile(first.toPath(), linked.toPath()))
        baseline(listOf(entry(first), entry(linked)))
        assertTrue(duplicates(index, roots).isEmpty())
        assertEquals("synthetic", first.readText())
        assertEquals("synthetic", linked.readText())
    }

    @Test fun fiveGiBSparseFileKeepsItsLongSizeAcrossLiveIndexAndLargeFileSearch() = runBlocking {
        val huge = file("large.bin")
        val size = 5L * 1024 * 1024 * 1024 + 137
        RandomAccessFile(huge, "rw").use { it.setLength(size) }
        val tiny = file("tiny.bin")
        val preview = browser.page(root, roots, Sort.SIZE, false, 1, 0, forceLive = true).single()
        assertEquals(huge.path, preview.path)
        assertEquals(size, preview.size)
        baseline(listOf(entry(tiny), entry(huge)))
        assertEquals(size, index.search("size:>4096MB", Sort.SIZE, 10).single().size)
        assertEquals(size + tiny.length(), index.stats().bytes)
        assertTrue(index.largestFolders().isEmpty())
    }

    @Test fun folderTotalsRespectSlashBoundariesHiddenPendingAndNestedAncestors() = runBlocking {
        val a = file("A/top.txt", "123")
        val deep = file("A/deep/X/long.pdf", "1234567")
        val adjacent = file("A-archive/sibling.zip", "12345")
        val percent = file("A%_/special", "12")
        val rootOnly = file("root-file", "1")
        val pending = file("A/download.part", "exclude")
        val hidden = file("A/deep/.hidden", "exclude")
        baseline(listOf(a, deep, adjacent, percent, rootOnly, pending, hidden).map(::entry))
        val totals = index.largestFolders(30)
        assertEquals(5, totals.size)
        val byPath = totals.associateBy { it.path.removePrefix(volume.root + "/") }
        assertEquals(10L, byPath.getValue("A").bytes)
        assertEquals(2L, byPath.getValue("A").count)
        assertEquals(7L, byPath.getValue("A/deep").bytes)
        assertEquals(7L, byPath.getValue("A/deep/X").bytes)
        assertEquals(5L, byPath.getValue("A-archive").bytes)
        assertEquals(2L, byPath.getValue("A%_").bytes)
        assertEquals(File(root, "A").path, index.largestFolders(1).single().path)
        assertEquals(18L, index.stats().bytes)
        assertEquals(5L, index.stats().count)
    }

    @Test fun relocationChangesOnlySelectedSubtreesAndKeepsOpenTabMultiplicity() {
        val options = UserOptions(context)
        val prior = File(root, "reports").path
        val sibling = File(root, "reports-old").path
        val next = File(root, "moved").path
        val child = prior + "/2026/budget.pdf"
        options.favorites = listOf(prior, sibling, child)
        options.recent = listOf(child, sibling)
        options.tabs = listOf(prior, sibling, prior)
        options.moved(prior, next)
        val reopened = UserOptions(context)
        assertEquals(listOf(next, sibling, next + "/2026/budget.pdf"), reopened.favorites)
        assertEquals(listOf(next + "/2026/budget.pdf", sibling), reopened.recent)
        assertEquals(listOf(next, sibling, next), reopened.tabs)
    }
}
