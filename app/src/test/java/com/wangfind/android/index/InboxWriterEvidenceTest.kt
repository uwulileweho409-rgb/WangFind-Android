package com.wangfind.android.index

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Sort
import com.wangfind.android.storage.FileFacts
import com.wangfind.android.storage.MediaHint
import java.io.File
import java.time.Instant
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

/** Synthetic MediaStore observations through the real attribution, writer and inbox SQL. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class InboxWriterEvidenceTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val database = "inbox-writers-${UUID.randomUUID()}.db"
    private lateinit var index: FileIndex
    private val root = "/synthetic-inbox"
    private val start = Instant.parse("2026-12-29T00:00:00Z").toEpochMilli()
    private val end = start + 86_400_000L
    private val pdfAdded = start + (45 * 60 + 29) * 1000L
    private val socialAdded = pdfAdded + 60_000L
    private val owner = "com.android.shell"
    private val registered = "媒体库登记的写入应用（包名：com.android.shell）"

    private suspend fun open() {
        index = FileIndex(context, database)
        index.setRoots(setOf(root))
    }

    @Before fun prepare() = runBlocking {
        open()
        // Complete the first scan before any arrival. The PDF has an eight-day-old mtime.
        val baseline = index.begin(root, true)
        index.finishDirectory(baseline, root)
        index.finish(baseline, true)
        assertTrue(index.isReady(root))
    }

    @After fun close() {
        if (::index.isInitialized) index.close()
        context.deleteDatabase(database)
    }

    private fun observation(
        token: String, social: Boolean, identity: String, writer: String?, added: Long,
        checked: Long = added + 1000L, previous: Entry? = null
    ): Entry {
        val directory = "$root/Download/WangFindJourney-$token"
        val relative = if (social) "wechat/flow-$token-social.txt" else "flow-$token-paper.pdf"
        return FileFacts.entry(
            File(directory, relative), root, false, if (social) 23L else 602L,
            if (social) added else added - 8 * 86_400_000L, identity, checked,
            MediaHint(added = added, owner = writer), old = previous,
            rules = emptyList(), appLabels = emptyMap(), registryReady = true
        )
    }

    private suspend fun publish(vararg entries: Entry): List<Entry> {
        val batch = index.begin(root, false)
        index.upsertObserved(batch, entries.toList(), emptyMap(), registryReady = true,
            sourceRules = emptyList(), appLabels = emptyMap())
        index.finish(batch, true)
        val saved = index.lookup(entries.map { it.path })
        return entries.map { saved.getValue(it.path) }
    }

    private suspend fun inbox(source: String, from: Long = start, until: Long = end) =
        index.search("", Sort.NEWEST, 20, inbox = true, from = from, until = until, source = source)

    @Test fun sameDaySourceFilterSeparatesDirectoryGuessesFromRegisteredWriters() = runBlocking<Unit> {
        val inputs = listOf(
            observation("ae987643", false, "1:11", null, pdfAdded),
            observation("ae987643", true, "1:12", null, socialAdded),
            observation("01f30a91", false, "1:21", owner, pdfAdded + 2000L),
            observation("01f30a91", true, "1:22", owner, socialAdded + 2000L)
        )
        val saved = publish(*inputs.toTypedArray())
        val (pdf, social, shellPdf, shellSocial) = saved
        assertEquals(4, saved.map { it.id }.toSet().size)
        for ((input, row) in inputs.zip(saved)) {
            assertTrue(row.id > 0)
            assertFalse(row.baseline)
            assertEquals(input.copy(id = row.id), row)
            assertEquals(input.added, row.eventTime)
            assertEquals(input.added + 1000L, row.seen)
        }
        assertEquals("位于下载目录，写入应用未知", pdf.evidence)
        assertEquals(35, pdf.confidence)
        assertEquals("根据目录推测，无法确认写入应用", social.evidence)
        assertEquals(55, social.confidence)
        for (row in listOf(shellPdf, shellSocial)) {
            assertEquals(owner, row.source)
            assertEquals(registered, row.evidence)
            assertEquals(95, row.confidence)
        }
        assertEquals(listOf(pdf), inbox("下载"))
        assertEquals(listOf(social), inbox("微信"))
        assertEquals(listOf(shellSocial, shellPdf), inbox(owner))
        assertEquals(listOf(shellSocial, social, shellPdf, pdf), inbox(""))
        // Same-day membership follows the addition time, with an exclusive upper bound.
        assertEquals(listOf(pdf), inbox("下载", pdfAdded, pdfAdded + 1L))
        assertTrue(inbox("微信", until = socialAdded).isEmpty())
        assertEquals(listOf(social), inbox("微信", from = socialAdded))
        assertEquals(listOf(shellPdf), inbox(owner, until = socialAdded))
    }

    @Test fun lateWriterEvidenceSurvivesReopenAndMissingOwnerWithoutRedatingEitherFile() = runBlocking<Unit> {
        val originals = publish(
            observation("01f30a91", false, "1:21", null, pdfAdded),
            observation("01f30a91", true, "1:22", null, socialAdded)
        )
        assertEquals(listOf(originals.first()), inbox("下载"))
        assertEquals(listOf(originals.last()), inbox("微信"))
        suspend fun rescan(previous: List<Entry>, writer: String?, at: Long): List<Entry> {
            val updated = publish(
                observation("01f30a91", false, "1:21", writer, pdfAdded, at, previous.first()),
                observation("01f30a91", true, "1:22", writer, socialAdded, at, previous.last())
            )
            for ((before, after) in originals.zip(updated)) {
                assertEquals(before.copy(source = owner, evidence = registered, confidence = 95, confirmed = at), after)
                assertEquals(before.eventTime, after.eventTime)
            }
            assertTrue(inbox("微信").isEmpty())
            assertTrue(inbox("下载").isEmpty())
            assertEquals(updated.reversed(), inbox(owner))
            assertTrue(inbox(owner, end, end + 86_400_000L).isEmpty())
            return updated
        }
        val identified = rescan(originals, owner, end + 1000L)
        index.close()
        open()
        val reopened = inbox(owner).reversed()
        assertEquals(identified, reopened)
        rescan(reopened, null, end + 2000L)
    }
}
