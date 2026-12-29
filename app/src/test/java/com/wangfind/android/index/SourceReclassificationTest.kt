package com.wangfind.android.index

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Sort
import com.wangfind.android.storage.FileFacts
import com.wangfind.android.storage.MediaHint
import com.wangfind.android.storage.SourceRule
import com.wangfind.android.storage.SourceRules
import com.wangfind.android.storage.sourceRegistryStamp
import java.io.File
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

/** Real native-SQLite index tests; no production files, package queries or permissions changed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class SourceReclassificationTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val databaseName = "sources-${UUID.randomUUID()}.db"
    private lateinit var index: FileIndex
    private val root = "/synthetic-source-volume"
    private val other = "/synthetic-offline-volume"

    @Before fun setUp() = runBlocking {
        SourceRules.replace(emptyList())
        FileFacts.replaceVisibleAppLabels(emptyMap())
        index = FileIndex(context, databaseName)
        index.setRoots(setOf(root, other))
    }

    @After fun tearDown() {
        if (::index.isInitialized) index.close()
        context.deleteDatabase(databaseName)
        SourceRules.replace(emptyList())
        FileFacts.replaceVisibleAppLabels(emptyMap())
    }

    private fun file(relative: String, base: String = root, owner: String? = null,
                     pending: Boolean = false): Entry = FileFacts.entry(
        File("$base/$relative"), base, false, 12L, 400L, relative,
        123456L, if (owner == null && !pending) null else MediaHint(owner = owner, pending = pending)
    )

    private suspend fun seed(base: String, vararg rows: Entry) {
        val scan = index.begin(base, true)
        index.upsert(scan, rows.toList())
        index.finish(scan, true)
    }

    private fun assertOnlySourceChanged(before: Entry, after: Entry) {
        assertEquals(before, after.copy(source = before.source, evidence = before.evidence,
            confidence = before.confidence))
    }

    @Test fun metadataPassPreservesHistoryPendingAndSearchIndex() = runBlocking<Unit> {
        val pdf = file("Download/Acme/毕业设计.pdf")
        val owner = file("Download/owner.pdf", owner = "com.example.app")
        val pending = file("Download/Acme/wait.pdf", pending = true)
        val legacy = file("Download/legacy.pdf").copy(
            source = "旧版来源", evidence = "媒体库登记的写入应用", confidence = 95
        )
        val elsewhere = file("Download/Acme/offline.pdf", base = other)
        seed(root, pdf, owner, pending, legacy)
        seed(other, elsewhere)
        index.remember("bysj")
        val before = index.lookup(listOf(pdf.path, owner.path, pending.path, legacy.path, elsewhere.path))
        val rules = listOf(
            SourceRule("directory", "Acme Files", directory = "Download/Acme"),
            SourceRule("package", "Example App", packageName = "com.example.app")
        )
        SourceRules.replace(rules)
        index.setRoots(setOf(root))
        assertTrue(index.reclassifySources(root, SourceRules.snapshot(), emptyMap()) { true } >= 2L)
        val after = index.lookup(listOf(pdf.path, owner.path, pending.path, legacy.path))
        for ((path, row) in after) assertOnlySourceChanged(before.getValue(path), row)
        assertEquals("Acme Files", after.getValue(pdf.path).source)
        assertEquals("Example App", after.getValue(owner.path).source)
        assertEquals(before.getValue(legacy.path), after.getValue(legacy.path))
        assertTrue(after.getValue(pending.path).pending)
        assertEquals(pdf.path, index.search("bysj", Sort.NAME, 10).single().path)
        assertEquals(pdf.path, index.search("source:\"acme files\"", Sort.NAME, 10).single().path)
        assertEquals(pdf.path, index.search("", Sort.NAME, 10, source = "Acme Files").single().path)
        assertEquals(listOf("bysj"), index.history())
        assertTrue("Acme Files" in index.sourceLabels())
        index.setRoots(setOf(root, other))
        // The offline/ungranted root is never touched by the first pass.
        assertEquals(before.getValue(elsewhere.path), index.get(elsewhere.path))
        index.reclassifySources(other, SourceRules.snapshot(), emptyMap()) { true }
        assertEquals("Acme Files", index.get(elsewhere.path)!!.source)
        SourceRules.replace(emptyList())
        index.reclassifySources(root, SourceRules.snapshot(), emptyMap()) { true }
        assertEquals("下载", index.get(pdf.path)!!.source)
        assertEquals("旧版来源", index.get(legacy.path)!!.source)
        assertTrue("Acme Files" !in index.sourceLabels() ||
            index.search("", Sort.NAME, 10, source = "Acme Files").all { it.root == other })
    }

    @Test fun removedDirectoryRuleCannotSurviveNormalUpsertAsStrongerEvidence() = runBlocking<Unit> {
        SourceRules.replace(listOf(SourceRule("directory", "Acme", directory = "Download/Acme")))
        val initial = file("Download/Acme/报告.pdf")
        seed(root, initial)
        assertEquals(55, index.get(initial.path)!!.confidence)
        SourceRules.replace(emptyList())
        val next = file("Download/Acme/报告.pdf")
        val scan = index.begin(root, false)
        index.upsert(scan, listOf(next))
        index.finish(scan, true)
        assertEquals("下载", index.get(initial.path)!!.source)
        assertEquals(35, index.get(initial.path)!!.confidence)
    }

    @Test fun lossOfGrantBeforeCommitRollsBackSourceOnlyChanges() = runBlocking<Unit> {
        val entry = file("Download/Acme/报告.pdf")
        seed(root, entry)
        val before = index.get(entry.path)!!
        SourceRules.replace(listOf(SourceRule("directory", "Acme", directory = "Download/Acme")))
        var checks = 0
        try {
            index.reclassifySources(root, SourceRules.snapshot(), emptyMap()) { ++checks < 3 }
            fail("Expected grant check to prevent commit")
        } catch (_: SecurityException) {
            assertEquals(before, index.get(entry.path))
        }
        index.setRoots(emptySet())
        assertTrue(index.sourceLabels().isEmpty())
        index.setRoots(setOf(root))
        assertEquals(before, index.get(entry.path))
    }

    @Test fun checkpointDigestIsStableAndHasUnambiguousFields() {
        val first = listOf(SourceRule("a", "bc", directory = "Download/Acme"))
        val second = listOf(SourceRule("ab", "c", directory = "Download/Acme"))
        val apps = linkedMapOf("com.first" to "First", "com.second" to "Second")
        assertEquals(sourceRegistryStamp(first, apps), sourceRegistryStamp(first, apps.entries.reversed().associate {
            it.key to it.value
        }))
        assertNotEquals(sourceRegistryStamp(first, apps), sourceRegistryStamp(second, apps))
    }
}
