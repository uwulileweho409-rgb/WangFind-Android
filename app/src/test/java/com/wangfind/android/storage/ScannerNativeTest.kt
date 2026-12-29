package com.wangfind.android.storage

import android.app.Application
import android.content.Context
import android.database.MatrixCursor
import android.database.sqlite.SQLiteException
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.index.FileIndex
import com.wangfind.android.index.IndexDatabase
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** Exercise real directory streams, checkpoints and native SQLite with synthetic metadata. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ScannerNativeTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val name = "scan-${UUID.randomUUID()}.db"
    private val bookName = "book-${UUID.randomUUID()}.db"
    private lateinit var index: FileIndex
    private lateinit var book: DirectoryBook
    private lateinit var options: UserOptions
    private lateinit var scanner: Scanner
    private lateinit var volume: Volume
    private val root get() = volume.root
    private var clock = 9000L
    private var unavailable = false
    private var denied: String? = null
    private var pause: String? = null
    private var failOn: String? = null
    private val media = mutableMapOf<String, Pair<Int?, Int?>>()
    private val touched = mutableSetOf<String>()
    private val syntheticFacts = mutableMapOf<String, Facts>()

    @Before fun prepare() = runBlocking {
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "scan-").toRealPath().toFile()
        volume = Volume(directory, "测试卷", "external_primary")
        book = DirectoryBook(context, bookName)
        options = UserOptions(context)
        open()
    }

    private suspend fun open() {
        index = FileIndex(context, name)
        index.setRoots(setOf(root))
        val catalog = MediaCatalog { _, columns, _, _ ->
            if (unavailable) throw SecurityException("provider disabled")
            MatrixCursor(columns).also { cursor ->
                // Never report date changes. Only a lifecycle-aware pass can find these updates.
                if (columns.size > 1) for ((name, flags) in media) {
                    cursor.addRow(columns.map { key ->
                        when (key) {
                            "_display_name" -> name
                            "date_added" -> 0L
                            "is_pending" -> flags.first
                            "is_trashed" -> flags.second
                            else -> null
                        }
                    }.toTypedArray())
                }
            }
        }
        scanner = Scanner(index, book, catalog, options, readFacts = { file ->
            if (file.name == failOn) throw CancellationException("synthetic stop")
            if (file.name == denied) throw SecurityException("synthetic denial")
            if (file.name == pause) clock += 1800L
            touched.add(file.path)
            val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
            syntheticFacts[file.path] ?: Facts(
                attrs.isDirectory, attrs.size(), attrs.lastModifiedTime().toMillis(), attrs.fileKey().toString()
            )
        }, elapsed = { clock }, stillGranted = { true })
    }

    @After fun clean() {
        if (::index.isInitialized) index.close()
        if (::book.isInitialized) book.close()
        context.deleteDatabase(name)
        context.deleteDatabase(bookName)
        if (::volume.isInitialized && volume.dir.parentFile == context.cacheDir.canonicalFile &&
            volume.dir.name.startsWith("scan-")
        ) check(volume.dir.deleteRecursively())
    }

    private fun fixture(path: String): File = File(root, path).apply {
        parentFile!!.mkdirs()
        writeText("fixture")
    }

    private suspend fun scan(request: Request) = scanner.scan(listOf(volume), request, {}, {})
    private suspend fun scan(scope: Scope) = scan(Request(scope))

    // A first visit can index children before the parent has ever been listed.
    private suspend fun directlyListedChild(): File {
        scan(Scope.VERIFY)
        val child = fixture("recent/child.txt")
        scan(Request(directories = setOf(child.parentFile!!), shallow = true))
        assertNull(index.get(child.parent!!))
        assertNotNull(index.get(child.path))
        return child
    }

    private fun repair(tree: File) = Request(
        directories = setOf(volume.dir, tree), publishedTrees = setOf(tree), shallow = true
    )

    @Test fun missingTreeWithoutAnIndexedParentRowRetiresOnlyAfterACompleteParentListing() = runBlocking<Unit> {
        val child = directlyListedChild()
        val tree = child.parentFile!!
        // Allocate the sibling while the old inode is still live. An immediate
        // inode reuse could otherwise turn the setup itself into a move hint.
        val sibling = fixture("recent-other/other.txt")
        scan(Request(directories = setOf(sibling.parentFile!!), shallow = true))
        check(child.delete() && tree.delete())
        assertNotNull(index.get(child.path))
        denied = sibling.parentFile!!.name
        assertTrue(scan(repair(tree)).skipped > 0)
        assertNotNull("denied metadata cannot authorize a removal", index.get(child.path))
        assertTrue(book.page(root, "").any { it.path == tree.path })
        denied = null
        scan(repair(tree))
        assertNull("the child no longer exists and has no directory row to carry a stale mark", index.get(child.path))
        assertNotNull("a prefix sibling must survive", index.get(sibling.path))
        assertFalse(book.page(root, "").any { it.path == tree.path })
        scan(Scope.REFRESH)
        assertNull(index.get(child.path))
    }

    private val oldStat = Facts(false, 7L, 1_577_836_800_000L, "device:41")

    private suspend fun pendingChild(): File {
        syntheticFacts[File(root, "recent/child.txt").path] = oldStat
        val child = directlyListedChild()
        val row = checkNotNull(index.get(child.path))
        assertTrue(row.pending)
        assertEquals(oldStat.identity, row.identity)
        assertEquals(oldStat.bytes, child.length())
        return child
    }

    private suspend fun listSyntheticSibling(facts: Facts): File {
        val sibling = fixture("recent-other/other.txt")
        assertEquals(facts.bytes, sibling.length())
        syntheticFacts[sibling.path] = facts
        scan(Request(directories = setOf(sibling.parentFile!!), shallow = true))
        assertEquals(facts.identity, checkNotNull(index.get(sibling.path)).identity)
        return sibling
    }

    private suspend fun checkSiblingCreatedAfterRemoval(facts: Facts) {
        val child = pendingChild()
        val tree = child.parentFile!!
        val oldId = checkNotNull(index.get(child.path)).id
        check(child.delete() && tree.delete())
        val sibling = listSyntheticSibling(facts)
        val afterSibling = index.get(child.path)
        denied = sibling.parentFile!!.name
        assertTrue(scan(repair(tree)).skipped > 0)
        assertNotNull("the sibling listing alone cannot identify an unrelated pending file", afterSibling)
        assertTrue(oldId != checkNotNull(index.get(sibling.path)).id)
        assertNotNull("denied metadata cannot authorize a removal", index.get(child.path))
        assertTrue(book.page(root, "").any { it.path == tree.path })
        denied = null
        scan(repair(tree))
        assertNull("the old folder has now been confirmed missing", index.get(child.path))
        assertNotNull("a prefix sibling must survive", index.get(sibling.path))
        assertFalse(book.page(root, "").any { it.path == tree.path })
        scan(Scope.REFRESH)
        assertNull(index.get(child.path))
    }

    @Test fun differentInodeAfterRemovalDoesNotConsumeAnOrphanBeforeParentConfirmation() = runBlocking<Unit> {
        checkSiblingCreatedAfterRemoval(oldStat.copy(identity = "device:42"))
    }

    @Test fun reusedInodeWithDifferentMtimeCannotConsumeAnUnrelatedPendingChild() = runBlocking<Unit> {
        checkSiblingCreatedAfterRemoval(oldStat.copy(modified = oldStat.modified + 60_000L))
    }

    @Test fun matchingFingerprintOfARealMoveCarriesTheRowWithoutPublishingItEarly() = runBlocking<Unit> {
        val child = pendingChild()
        val oldId = checkNotNull(index.get(child.path)).id
        val moved = File(root, "recent-other/other.txt")
        check(moved.parentFile!!.mkdir())
        Files.move(child.toPath(), moved.toPath())
        syntheticFacts[moved.path] = oldStat
        scan(Request(directories = setOf(moved.parentFile!!), shallow = true))
        val current = checkNotNull(index.get(moved.path))
        assertEquals(oldId, current.id)
        assertTrue(current.pending)
        assertNull(index.get(child.path))
    }

    @Test fun matchingInodeAtALivePathDoesNotProveAMove() = runBlocking<Unit> {
        val child = pendingChild()
        val oldId = checkNotNull(index.get(child.path)).id
        val sibling = listSyntheticSibling(oldStat)
        assertEquals(oldId, checkNotNull(index.get(child.path)).id)
        assertTrue(oldId != checkNotNull(index.get(sibling.path)).id)
    }

    @Test fun matchingInodeWhenTheOldPathCannotBeResolvedDoesNotProveAMove() = runBlocking<Unit> {
        val child = pendingChild()
        val oldId = checkNotNull(index.get(child.path)).id
        val parent = child.parentFile!!
        check(parent.renameTo(File(root, "parked")))
        // An ancestor loop produces ELOOP even when the test process can read
        // every directory. Absence and existence are both unproven.
        Files.createSymbolicLink(parent.toPath(), parent.toPath())
        try {
            assertFalse(Files.exists(child.toPath(), LinkOption.NOFOLLOW_LINKS))
            assertFalse(Files.notExists(child.toPath(), LinkOption.NOFOLLOW_LINKS))
            val sibling = listSyntheticSibling(oldStat)
            assertEquals(oldId, checkNotNull(index.get(child.path)).id)
            assertTrue(oldId != checkNotNull(index.get(sibling.path)).id)
        } finally {
            Files.delete(parent.toPath())
        }
    }

    @Test fun regularFileReplacingAnUnindexedDirectorySurvivesDescendantCleanup() = runBlocking<Unit> {
        val child = directlyListedChild()
        val tree = child.parentFile!!
        check(child.delete() && tree.delete())
        tree.writeText("new occupant")
        scan(repair(tree))
        val replacement = checkNotNull(index.get(tree.path))
        assertFalse(replacement.dir)
        assertEquals(tree.length(), replacement.size)
        assertNull("children of the old folder must not remain searchable", index.get(child.path))
        assertEquals("new occupant", tree.readText())
    }

    @Test fun grantLossAfterParentCommitCannotAuthorizeDescendantCleanup() = runBlocking<Unit> {
        val child = directlyListedChild()
        val tree = child.parentFile!!
        check(child.delete() && tree.delete())
        // The parent only becomes current when the index and book have both
        // committed this pass. Revoke before the separate orphan cleanup.
        check(volume.dir.setLastModified(1_577_836_800_000L))
        val stamp = volume.dir.lastModified()
        assertFalse(book.current(root, volume.dir, stamp))
        val catalog = MediaCatalog { _, columns, _, _ -> MatrixCursor(columns) }
        val guarded = Scanner(index, book, catalog, options) { !book.current(root, volume.dir, stamp) }
        val failure = runCatching { guarded.scan(listOf(volume), repair(tree), {}, {}) }.exceptionOrNull()
        assertTrue(failure is SecurityException)
        assertNotNull(index.get(child.path))
        assertTrue(book.page(root, "").any { it.path == tree.path })
        scan(repair(tree))
        assertNull(index.get(child.path))
    }

    @Test fun replacingTheIndexedTreeRootMustNotPruneFreshlyPublishedChildren() = runBlocking<Unit> {
        val old = fixture("shared/old.txt")
        val tree = old.parentFile!!
        scan(Scope.VERIFY)
        val identity = checkNotNull(index.get(tree.path)).identity
        // Keep the old inode alive, so reuse cannot mask a same-path replacement.
        check(tree.renameTo(File(root, "parked")))
        val fresh = fixture("shared/new.txt")
        scan(repair(tree))
        assertTrue(identity != checkNotNull(index.get(tree.path)).identity)
        assertNull(index.get(old.path))
        assertNotNull("parent replacement must precede the listing of its new contents", index.get(fresh.path))
    }

    @Test fun mergedDeepListingCannotRunAheadOfItsReplacingAncestor() = runBlocking<Unit> {
        val old = fixture("published/deep/replaced/leaf/old.txt")
        val tree = File(root, "published")
        val leaf = old.parentFile!!
        scan(Scope.VERIFY)
        check(leaf.parentFile!!.renameTo(File(root, "parked")))
        val fresh = fixture("published/deep/replaced/leaf/new.txt")
        // A simultaneous browser refresh can request the deepest child without
        // explicitly listing its intermediate ancestors.
        scan(Request(directories = setOf(volume.dir, tree, leaf), publishedTrees = setOf(tree), shallow = true))
        assertNull(index.get(old.path))
        assertNotNull("an intermediate replacement must not undo the merged child listing", index.get(fresh.path))
    }

    @Test fun replacementDirectoryWithMatchingTimestampsStillPublishesItsNewDescendants() = runBlocking<Unit> {
        val old = fixture("shared/sub/old.txt")
        scan(Scope.VERIFY)
        val tree = File(root, "shared")
        val sub = old.parentFile!!
        val prior = sub.lastModified()
        check(old.delete())
        val fresh = fixture("shared/sub/new.txt")
        check(sub.setLastModified(prior))
        scan(repair(tree))
        assertNotNull("a published tree is explicit even when a nested timestamp is unchanged", index.get(fresh.path))
        assertNull(index.get(old.path))
    }

    @Test fun appMoveIntoPreviouslyIgnoredDirectoryMustNotLeaveSearchableOrphan() = runBlocking<Unit> {
        val source = fixture("Download/secret.pdf")
        val excluded = File(root, "Download/skip").also { check(it.mkdir()) }
        val target = File(excluded, source.name)
        options.ignored = listOf("skip")
        scan(Scope.VERIFY)
        val newest = com.wangfind.android.model.Sort.NEWEST
        assertEquals(1, index.search("secret", newest, 10).size)
        assertNull(index.get(excluded.path))
        Files.move(source.toPath(), target.toPath())
        // Reproduce metadata left behind by the earlier same-volume move code.
        options.moved(source.path, target.path)
        index.relocate(source.path, target.path, root)
        scan(Request(Scope.FOREGROUND, setOf(checkNotNull(source.parentFile), source, excluded)))
        scan(Scope.REFRESH)
        assertEquals("fixture", target.readText())
        assertEquals("Ignored destination remains searchable with no indexed parent", 0,
            index.search("secret", newest, 10).size)
    }

    @Test fun interruptionBelowPreviouslyUnreadableDirectoryKeepsItsPendingScope() = runBlocking<Unit> {
        val file = fixture("layer/deep/child/old.note")
        check(file.setLastModified(1_577_836_800_000L))
        options.ignored = listOf("*.note")
        scan(Scope.VERIFY)
        assertNull(index.get(file.path))

        options.ignored = emptyList()
        denied = "child"
        assertTrue(scan(Scope.REFRESH).skipped > 0)
        denied = null
        failOn = file.name
        assertTrue(runCatching { scan(Scope.REFRESH) }.exceptionOrNull() is CancellationException)
        failOn = null

        index.close()
        options = UserOptions(context)
        open()
        val next = scan(Scope.VERIFY)
        clock += 1450
        scan(Request(directories = next.retry, confirmations = 1))
        val restored = checkNotNull(index.get(file.path))
        assertTrue(restored.baseline && !restored.pending)
    }

    @Test fun skippedReincludedFileKeepsBaselineOnLaterRefresh() = runBlocking<Unit> {
        val file = fixture("层一/层二/旧作.note")
        check(file.setLastModified(1_577_836_800_000L))
        options.ignored = listOf("*.note")
        scan(Scope.VERIFY)
        assertNull(index.get(file.path))
        options.ignored = emptyList()
        denied = file.name
        assertTrue(scan(Scope.REFRESH).skipped > 0)
        denied = null
        index.close()
        options = UserOptions(context)
        open()
        val retry = scan(Scope.REFRESH)
        clock += 1450
        scan(Request(directories = retry.retry, confirmations = 1))
        val row = checkNotNull(index.get(file.path))
        assertTrue("A skipped re-included file must remain history", row.baseline && !row.pending)
    }

    @Test fun twoFullRuleSetsSurviveTheSameDirectoryBeingTemporarilyUnreadable() = runBlocking<Unit> {
        val first = fixture("layer/deep/a.note")
        val second = File(root, "layer/deep/b.old")
        // An unreadable ancestor prevents observing either file in the intervening pass.
        options.ignored = List(99) { "a$it" } + "*.note"
        scan(Scope.VERIFY)
        assertNull(index.get(first.path))
        assertNull(index.get(second.path))
        denied = "deep"
        options.ignored = List(99) { "b$it" } + "*.old"
        assertTrue(scan(Scope.REFRESH).skipped > 0)
        fixture("layer/deep/b.old")
        options.ignored = emptyList()
        assertTrue(scan(Scope.REFRESH).skipped > 0)
        denied = null
        index.close()
        options = UserOptions(context)
        open()
        val changed = scan(Scope.VERIFY)
        clock += 1450
        scan(Request(directories = changed.retry, confirmations = 1))
        for (path in listOf(first, second)) {
            val entry = checkNotNull(index.get(path.path))
            assertTrue("New visibility alone is not evidence of arrival: ${path.name}",
                entry.baseline && !entry.pending)
        }
    }

    @Test fun initialScanInterruptedWithRuleResumesAfterRuleWasCleared() = runBlocking<Unit> {
        val file = fixture("层一/层二/旧作.note")
        val later = fixture("层一/层二/子目录/中断.txt")
        options.ignored = listOf("*.note")
        failOn = later.name
        assertTrue(runCatching { scan(Scope.VERIFY) }.exceptionOrNull() is CancellationException)
        failOn = null
        options.ignored = emptyList()
        index.close()
        options = UserOptions(context)
        open()
        scan(Scope.VERIFY)
        assertNotNull("Clean parent checkpoint came from a different rule set", index.get(file.path))
    }

    @Test fun skippedVisibleSiblingDoesNotKeepIgnoredNamesSearchable() = runBlocking<Unit> {
        fixture("level/deep/secret.pdf")
        val sibling = fixture("level/deep/visible.txt")
        scan(Scope.VERIFY)
        val newest = com.wangfind.android.model.Sort.NEWEST
        assertEquals(1, index.search("secret", newest, 10).size)
        options.ignored = listOf("*.pdf")
        denied = sibling.name
        assertTrue(scan(Scope.REFRESH).skipped > 0)
        assertEquals("An unreadable sibling is not a reason to keep an explicit ignore match", 0,
            index.search("secret", newest, 10).size)
        assertEquals("fixture", File(root, "level/deep/secret.pdf").readText())
        assertNotNull("A failed read is not evidence of deletion", index.get(sibling.path))
        denied = null
        index.close()
        options = UserOptions(context)
        open()
        scan(Scope.VERIFY)
        assertEquals("Ignored file still searchable after successful verify", 0,
            index.search("secret", newest, 10).size)
    }

    @Test fun reApplyingRuleAfterInterruptedFlushPurgesPartialResults() = runBlocking<Unit> {
        val file = fixture("level/deep/secret.note")
        options.ignored = listOf("*.note")
        scan(Scope.VERIFY)
        assertNull(index.get(file.path))
        options.ignored = emptyList()
        pause = file.name
        val request = Request(scope = Scope.REFRESH, closed = setOf(file.path))
        val interrupted = runCatching {
            scanner.scan(listOf(volume), request, {}, {
                if (file.path in touched) throw CancellationException("stop after flush before stage")
            })
        }.exceptionOrNull()
        assertTrue(interrupted is CancellationException)
        val newest = com.wangfind.android.model.Sort.NEWEST
        assertEquals(1, index.search("secret", newest, 10).size)
        pause = null
        options.ignored = listOf("*.note")
        index.close()
        options = UserOptions(context)
        open()
        scan(Scope.VERIFY)
        assertEquals("Reverted rule did not purge partially committed item", 0,
            index.search("secret", newest, 10).size)
    }

    @Test fun pendingBeforeDirectoryExclusionNotReleasedOnMissingMedia() = runBlocking<Unit> {
        val file = fixture("level/skip/writing.pdf")
        media[file.name] = 1 to 0
        scan(Scope.VERIFY)
        assertTrue(checkNotNull(index.get(file.path)).pending)
        options.ignored = listOf("skip")
        scan(Scope.REFRESH)
        assertNull(index.get(file.path))
        options.ignored = emptyList()
        unavailable = true
        val first = scan(Scope.REFRESH)
        clock += 1450
        scan(Request(directories = first.retry, confirmations = 1))
        assertTrue("Known pending file became ready while provider unavailable",
            checkNotNull(index.get(file.path)).pending)
    }

    @Test fun laterPositiveDuringSettlingThenClosedIsNotHistorical() = runBlocking<Unit> {
        val file = fixture("level/skip/transfer.pdf")
        options.ignored = listOf("skip")
        scan(Scope.VERIFY)
        options.ignored = emptyList()
        unavailable = true
        scan(Scope.REFRESH)
        assertTrue(checkNotNull(index.get(file.path)).pending)
        unavailable = false
        media[file.name] = 1 to 0
        val parent = checkNotNull(file.parentFile)
        scan(Request(directories = setOf(parent)))
        assertTrue(checkNotNull(index.get(file.path)).pending)
        media[file.name] = 0 to 0
        scan(Request(directories = setOf(parent), closed = setOf(file.path)))
        val row = checkNotNull(index.get(file.path))
        assertFalse("Published transfer promoted to history", row.pending || row.baseline)
    }

    @Test fun offlineVolumeComesBackRestoredBaseline() = runBlocking<Unit> {
        val file = fixture("level/deep/reincluded.note")
        options.ignored = listOf("*.note")
        scan(Scope.VERIFY)
        index.setRoots(emptySet())
        options.ignored = emptyList()
        scanner.scan(emptyList(), Request(Scope.REFRESH), {}, {})
        assertEquals(listOf("*.note"), options.indexedRules(root))
        index.setRoots(setOf(root))
        val first = scan(Scope.VERIFY)
        clock += 1450
        scan(Request(directories = first.retry, confirmations = 1))
        assertTrue(checkNotNull(index.get(file.path)).baseline)
    }

    @Test fun reIncludingAMovedHistoricalFileAfterTheMoveHintExpiresDoesNotInventADownload() = runBlocking<Unit> {
        val source = fixture("Download/原有论文.pdf")
        val excluded = File(root, "Download/不索引").also { check(it.mkdir()) }
        check(source.setLastModified(1_577_836_800_000L))
        scan(Scope.VERIFY)
        val original = checkNotNull(index.get(source.path))
        assertTrue(original.baseline)
        options.ignored = listOf(excluded.name)
        scan(Scope.REFRESH)
        val target = File(excluded, source.name)
        Files.move(source.toPath(), target.toPath())
        scan(Scope.VERIFY)
        assertNull(index.get(source.path))
        assertNull(index.get(target.path))
        index.close()
        // Expire the path-free move hint in this test's private DB. Waiting two
        // minutes on a wall clock would make this regression nondeterministic.
        IndexDatabase(context, name).use { helper ->
            helper.writableDatabase.execSQL("UPDATE recent_moves SET expires=0")
        }
        options = UserOptions(context)
        open()
        options.ignored = emptyList()
        val unrelated = fixture("Download/本次新下载.pdf")
        check(unrelated.setLastModified(original.modified))
        val observed = scan(Scope.REFRESH)
        assertTrue(checkNotNull(index.get(target.path)).pending)
        clock += 1450
        scan(Request(directories = observed.retry, confirmations = 1))
        val row = checkNotNull(index.get(target.path))
        assertFalse(row.pending)
        assertTrue("Restoring visibility must not turn historical data into an arrival", row.baseline)
        assertEquals(original.eventTime, row.eventTime)
        assertEquals("fixture", target.readText())
        val arrived = checkNotNull(index.get(unrelated.path))
        assertFalse(arrived.baseline || arrived.pending)
        assertTrue(arrived.eventTime > original.eventTime)
        val next = fixture("Download/不索引/后来新增.pdf")
        scan(Request(directories = setOf(excluded), closed = setOf(next.path)))
        assertFalse(checkNotNull(index.get(next.path)).baseline)
    }

    @Test fun interruptedRuleRefreshReopensOnlyPreviouslyExcludedNamesOnResume() = runBlocking<Unit> {
        val restored = fixture("层一/层二/旧作.note")
        val retained = fixture("层一/层二/保留.pdf")
        val stillHidden = fixture("层一/层二/隐藏.doc")
        options.ignored = listOf("*.note", "*.doc")
        scan(Scope.VERIFY)
        val existing = checkNotNull(index.get(retained.path))
        assertNull(index.get(restored.path))
        options.ignored = listOf("*.doc")
        failOn = restored.name
        assertTrue(runCatching { scan(Scope.REFRESH) }.exceptionOrNull() is CancellationException)
        index.close()
        options = UserOptions(context)
        failOn = null
        touched.clear()
        open()
        val resumed = scan(Scope.FOREGROUND)
        assertTrue("Rule changes survive a stopped refresh even if directory mtime is unchanged",
            restored.path in touched)
        clock += 1450
        scan(Request(directories = resumed.retry, confirmations = 1))
        val row = checkNotNull(index.get(restored.path))
        assertTrue(row.baseline && !row.pending)
        assertNull(index.get(stillHidden.path))
        assertEquals(existing.seen, checkNotNull(index.get(retained.path)).seen)
        touched.clear()
        scan(Scope.FOREGROUND)
        assertFalse("A completed rule change must not force every resume to rescan", restored.path in touched)
    }

    @Test fun reIncludedPendingAndClosedDownloadsAreNotPromotedToHistory() = runBlocking<Unit> {
        options.ignored = listOf("未索引")
        val pending = fixture("未索引/进行中.pdf")
        val live = fixture("未索引/刚写入.txt")
        val historical = fixture("未索引/子目录/库存.txt")
        media[pending.name] = 1 to 0
        scan(Scope.VERIFY)
        options.ignored = emptyList()
        val first = scan(Request(scope = Scope.REFRESH, closed = setOf(live.path)))
        assertTrue(checkNotNull(index.get(pending.path)).pending)
        val closed = checkNotNull(index.get(live.path))
        assertFalse(closed.pending || closed.baseline)
        clock += 1450
        scan(Request(directories = first.retry, confirmations = 1))
        media[pending.name] = 0 to 0
        scan(Request(directories = setOf(checkNotNull(pending.parentFile)), closed = setOf(pending.path)))
        val published = checkNotNull(index.get(pending.path))
        assertFalse(published.pending || published.baseline)
        assertTrue(checkNotNull(index.get(historical.path)).baseline)
    }

    @Test fun foregroundRecoversAnInterruptedConfirmationBelowUnchangedAncestors() = runBlocking<Unit> {
        val old = fixture("未监听/深层/目录/保留.txt")
        scan(Scope.VERIFY)
        val next = fixture("未监听/深层/目录/新文件.pdf")
        val folder = checkNotNull(next.parentFile)
        val first = scan(Request(directories = setOf(folder)))
        assertEquals(setOf(folder), first.retry)
        assertTrue(checkNotNull(index.get(next.path)).pending)
        // The screen went away before its delayed confirmation. Foreground() can
        // run a lightweight pass for five minutes after the previous full check.
        clock += 1450L
        touched.clear()
        scan(Scope.FOREGROUND)
        assertTrue(next.path in touched)
        val ready = checkNotNull(index.get(next.path))
        assertFalse(ready.pending)
        assertFalse(ready.baseline)
        assertTrue(checkNotNull(index.get(old.path)).baseline)
        assertTrue(book.current(root, folder, folder.lastModified()))
    }

    @Test fun aMissedPublicationAfterCloseIsRecheckedWithoutReusingTheClose() = runBlocking<Unit> {
        fixture("Download/来源/旧文件.txt")
        scan(Scope.VERIFY)
        val file = fixture("Download/来源/新文件.pdf")
        val folder = checkNotNull(file.parentFile)
        media[file.name] = 1 to 0
        val first = scan(Request(directories = setOf(folder), closed = setOf(file.path)))
        val original = checkNotNull(index.get(file.path))
        assertTrue(original.pending)
        assertEquals(setOf(folder), first.retry)
        assertEquals(clock + 450L, first.retryAt)
        // There is no second observer notification. The producer alone clears IS_PENDING.
        media[file.name] = 0 to 0
        clock = first.retryAt
        val published = scan(Request(directories = first.retry, confirmations = 1))
        assertTrue(checkNotNull(index.get(file.path)).pending)
        assertEquals(setOf(folder), published.retry)
        assertEquals(clock + 1350L, published.retryAt)
        clock += 1349
        val early = scan(Request(directories = published.retry, confirmations = 2))
        assertTrue(checkNotNull(index.get(file.path)).pending)
        assertEquals(published.retryAt, early.retryAt)
        clock++
        scan(Request(directories = early.retry, confirmations = 3))
        val ready = checkNotNull(index.get(file.path))
        assertFalse(ready.pending)
        assertFalse(ready.baseline)
        assertEquals(original.seen, ready.seen)
    }

    @Test fun pendingRecheckIsBoundedAndSkipsTemporaryAndTrashedNames() = runBlocking<Unit> {
        scan(Scope.VERIFY)
        val file = fixture("Download/下载中.pdf")
        val temporary = fixture("Download/下载中.pdf.crdownload")
        val trashed = fixture("Download/回收.pdf")
        val folder = checkNotNull(file.parentFile)
        media[file.name] = 1 to 0
        media[temporary.name] = 1 to 0
        media[trashed.name] = 1 to 1
        val pending = scan(Request(directories = setOf(folder), closed = setOf(file.path)))
        assertEquals(setOf(folder), pending.retry)
        clock += 3000
        assertTrue(scan(Request(directories = pending.retry, confirmations = 1)).retry.isEmpty())
        val excluded = scan(Request(directories = setOf(folder), closed = setOf(temporary.path, trashed.path)))
        assertTrue(excluded.retry.isEmpty())
        for (input in listOf(file, temporary, trashed)) {
            assertTrue(checkNotNull(index.get(input.path)).pending)
        }
    }

    @Test fun aNewScannerReopensTheDirtyCheckpointAndRequiresFreshStability() = runBlocking<Unit> {
        fixture("未监听/深层/目录/保留.txt")
        scan(Scope.VERIFY)
        val file = fixture("未监听/深层/目录/重开.pdf")
        val folder = checkNotNull(file.parentFile)
        scan(Request(directories = setOf(folder)))
        val first = checkNotNull(index.get(file.path))
        assertTrue(first.pending)
        index.close()
        book.close()
        clock += 60_000
        book = DirectoryBook(context, bookName)
        open()
        val resumed = scan(Scope.VERIFY)
        assertEquals(setOf(folder), resumed.retry)
        assertTrue(checkNotNull(index.get(file.path)).pending)
        assertEquals(clock + 1350, resumed.retryAt)
        clock = resumed.retryAt
        scan(Request(directories = resumed.retry, confirmations = 1))
        val ready = checkNotNull(index.get(file.path))
        assertFalse(ready.pending)
        assertFalse(ready.baseline)
        assertEquals(first.seen, ready.seen)
    }

    @Test fun coalescedDownloadsKeepTheLastRequiredDeadlineWithoutRestartingTheWait() = runBlocking<Unit> {
        fixture("Download/组/旧.txt")
        scan(Scope.VERIFY)
        val files = (1..5).map { n ->
            val file = fixture("Download/组/第$n.pdf")
            clock += 150
            val retry = scan(Request(directories = setOf(checkNotNull(file.parentFile))))
            assertEquals(clock + 1350, retry.retryAt)
            file
        }
        val folder = checkNotNull(files.first().parentFile)
        val due = clock + 1350
        clock += 750
        val early = scan(Request(directories = setOf(folder), confirmations = 1))
        assertFalse(checkNotNull(index.get(files.first().path)).pending)
        assertTrue(checkNotNull(index.get(files.last().path)).pending)
        assertEquals(due, early.retryAt)
        clock = early.retryAt
        val finished = scan(Request(directories = early.retry, confirmations = 2))
        assertTrue(finished.retry.isEmpty())
        for (file in files) assertFalse(checkNotNull(index.get(file.path)).pending)
    }

    @Test fun sameInodeWithChangedSizeWaitsAgainWithoutBecomingNew() = runBlocking<Unit> {
        val item = fixture("目录/旧文件.txt")
        scan(Scope.VERIFY)
        val before = checkNotNull(index.get(item.path))
        assertFalse(before.pending)
        item.appendText("another write")
        val request = Request(directories = setOf(item.parentFile!!))
        val changed = scan(request)
        assertTrue(item.parentFile!! in changed.retry)
        assertTrue(checkNotNull(index.get(item.path)).pending)
        clock += 1450L
        scan(request)
        val ready = checkNotNull(index.get(item.path))
        assertFalse(ready.pending)
        assertTrue(ready.baseline)
        assertEquals(before.eventTime, ready.eventTime)
        assertEquals(item.length(), ready.size)
    }

    @Test fun mediaOnlyNotificationsRetainPositivePendingAndTrashAcrossQueryFailures() = runBlocking<Unit> {
        val item = fixture("未监听/深层/文件.pdf")
        media[item.name] = 1 to 0
        scan(Scope.VERIFY)
        assertTrue(checkNotNull(index.get(item.path)).pending)
        val update = Request(media = true)
        unavailable = true
        repeat(2) {
            clock += 1500
            touched.clear()
            scan(update)
            assertTrue(item.path in touched)
            assertTrue(checkNotNull(index.get(item.path)).pending)
        }
        unavailable = false
        media[item.name] = null to 0
        clock += 1500
        scan(update)
        assertTrue(checkNotNull(index.get(item.path)).pending)
        media[item.name] = 0 to 1
        scan(update)
        assertTrue(checkNotNull(index.get(item.path)).pending)
        media[item.name] = 0 to null
        repeat(2) {
            clock += 1500
            scan(update)
            assertTrue(checkNotNull(index.get(item.path)).pending)
        }
        media[item.name] = 0 to 0
        clock += 1500
        val publish = scan(update)
        assertTrue(item.parentFile!! in publish.retry)
        clock += 1500
        scan(Request(directories = publish.retry))
        assertFalse(checkNotNull(index.get(item.path)).pending)
        assertTrue(index.awaitingMedia(root).isEmpty())
    }

    @Test fun localEditDuringAnInterruptedBaselineInvalidatesItsStagedListingEvenAtTheSameTimestamp() =
        runBlocking<Unit> {
            val old = fixture("recent/old.txt")
            val interrupted = fixture("recent/deep/stop.txt")
            val parent = old.parentFile!!
            failOn = interrupted.name
            assertTrue(runCatching { scan(Scope.VERIFY) }.exceptionOrNull() is CancellationException)
            assertTrue(index.canResume(root))
            assertTrue(book.page(root, "").any { it.path == parent.path && it.staged && it.checked > 0 })
            val stamp = parent.lastModified()
            check(old.delete())
            val fresh = fixture("recent/new.txt")
            check(parent.setLastModified(stamp))
            failOn = null
            val local = scan(Request(directories = setOf(parent), shallow = true))
            assertEquals("an edit must not bootstrap the volume", 0, local.directoriesEnumerated)
            assertFalse(index.isReady(root))
            scan(Scope.VERIFY)
            assertTrue(index.isReady(root))
            assertNotNull("the edit followed the staged listing", index.get(fresh.path))
            assertNull("the retired file must not reappear on resume", index.get(old.path))
            assertNotNull(index.get(interrupted.path))
        }

    @Test fun resumedBaselineDescendsOnlyIntoInvalidatedPublishedTrees() = runBlocking<Unit> {
        val sibling = fixture("elsewhere/kept.txt")
        val old = fixture("branch/published/sub/old.txt")
        val stop = fixture("branch/published/sub/deep/stop.txt")
        failOn = stop.name
        assertTrue(runCatching { scan(Scope.VERIFY) }.exceptionOrNull() is CancellationException)
        val sub = old.parentFile!!
        val tree = sub.parentFile!!
        val stamp = sub.lastModified()
        check(old.delete())
        val fresh = fixture("branch/published/sub/new.txt")
        check(sub.setLastModified(stamp))
        failOn = null
        touched.clear()
        scan(Request(directories = setOf(tree.parentFile!!, tree), publishedTrees = setOf(tree), shallow = true))
        scan(Scope.VERIFY)
        assertNotNull(index.get(fresh.path))
        assertNull(index.get(old.path))
        assertFalse("a sibling with a reusable staged listing should stay untouched", sibling.path in touched)
    }

    @Test fun losingTheFileIndexDuringAnInitialScanInvalidatesCleanDirectoryCheckpoints() = runBlocking<Unit> {
        val first = fixture("资料/历史.pdf")
        val child = fixture("资料/未完成/stop.pdf")
        failOn = child.name
        val failure = runCatching { scan(Scope.VERIFY) }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertTrue(options.checking(root))
        assertFalse(index.isReady(root))
        assertTrue(index.canResume(root))
        assertNotNull(index.get(first.path))
        assertTrue(book.page(root, "").any { it.path == first.parent && it.staged && it.checked > 0 })
        index.close()
        assertTrue(context.deleteDatabase(name))
        failOn = null
        touched.clear()
        open()
        scan(Scope.VERIFY)
        assertTrue(first.path in touched)
        assertTrue(checkNotNull(index.get(first.path)).baseline)
        assertNotNull(index.get(child.path))
        assertTrue(index.isReady(root))
        assertFalse(options.checking(root))
    }

    @Test fun interruptionNeverCommitsAStaleRemovalButNextPassCanReconcileIt() = runBlocking<Unit> {
        val removed = fixture("待移除.txt")
        val survivor = fixture("子目录/保留.txt")
        scan(Scope.VERIFY)
        assertTrue(removed.delete())
        failOn = survivor.name
        val failure = runCatching { scan(Scope.REFRESH) }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertNotNull(index.get(removed.path))
        assertEquals("fixture", survivor.readText())
        failOn = null
        scan(Scope.VERIFY)
        assertNull(index.get(removed.path))
        assertNotNull(index.get(survivor.path))
    }

    @Test fun foregroundRechecksKnownDirectChildrenWhoseTimestampsChanged() = runBlocking<Unit> {
        val item = fixture("普通目录/第一个.pdf")
        scan(Scope.VERIFY)
        val parent = item.parentFile!!
        val next = fixture("普通目录/第二个.pdf")
        val stamp = book.page(root, "").single { it.path == parent.path }.stamp
        assertTrue(parent.setLastModified(stamp + 5000))
        val changes = scan(Scope.FOREGROUND)
        assertTrue(parent in changes.retry)
        assertTrue(checkNotNull(index.get(next.path)).pending)
        clock += 1500
        scan(Request(directories = changes.retry))
        assertFalse(checkNotNull(index.get(next.path)).pending)
    }

    @Test fun rollbackFailureDoesNotMaskTheOriginalDatabaseError() = runBlocking<Unit> {
        fixture("新文件.txt")
        index.close()
        IndexDatabase(context, name).use { helper ->
            val db = helper.writableDatabase
            db.execSQL("""CREATE TRIGGER stop_insert BEFORE INSERT ON files
                BEGIN SELECT RAISE(ABORT, 'synthetic-scan'); END;""")
            db.execSQL("""CREATE TRIGGER stop_cleanup BEFORE DELETE ON scans
                BEGIN SELECT RAISE(ABORT, 'synthetic-cleanup'); END;""")
        }
        open()
        val failure = runCatching { scan(Scope.VERIFY) }.exceptionOrNull()
        assertTrue(failure is SQLiteException)
        val cause = checkNotNull(failure)
        assertTrue(cause.message.orEmpty().contains("synthetic-scan"))
        val suppressed = generateSequence(cause) { it.cause }.flatMap { it.suppressed.asSequence() }
        assertTrue(suppressed.any { it.message.orEmpty().contains("synthetic-cleanup") })
        assertFalse(index.isReady(root))
        assertEquals("fixture", File(root, "新文件.txt").readText())
    }
}
