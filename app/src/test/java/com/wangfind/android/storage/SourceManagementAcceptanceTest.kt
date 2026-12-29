package com.wangfind.android.storage

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.model.Entry
import java.io.File
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Exercise custom rules through the actual FileFacts entry point and persisted store.
 * All data and files are synthetic; no filesystem permissions or installed-app data needed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
class SourceManagementAcceptanceTest {
    @get:Rule val temp = TemporaryFolder()
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private lateinit var previous: List<SourceRule>
    private lateinit var root: File
    private lateinit var store: SourceRuleStore

    @Before fun prepare() {
        previous = SourceRules.snapshot()
        root = temp.newFolder("volume").canonicalFile
        store = SourceRuleStore(context)
        store.save(emptyList())
        FileFacts.replaceVisibleAppLabels(emptyMap())
    }

    @After fun cleanup() {
        if (::store.isInitialized) store.save(emptyList())
        if (::previous.isInitialized) SourceRules.replace(previous)
        FileFacts.replaceVisibleAppLabels(emptyMap())
    }

    private fun file(relative: String): File = File(root, relative).apply {
        parentFile!!.mkdirs()
        writeBytes(byteArrayOf(11, 12, 13, 14))
    }

    private fun row(
        file: File,
        owner: String? = null,
        old: Entry? = null,
        now: Long = 1000
    ): Entry = FileFacts.entry(
        file, root.path, false, 4, 50, "test:42", now,
        hint = owner?.let { MediaHint(added = 80, owner = it) },
        old = old
    )

    private val rule = SourceRule("rule-a", "测试云盘", directory = "Download/Team")

    @Test fun addPersistRenameDeleteReclassifiesDirectoryEvidenceWithoutTouchingFiles() {
        val original = file("Download/Team/报告.pdf")
        val bytes = original.readBytes()
        val modified = original.lastModified()
        val initial = row(original).copy(baseline = true)
        assertEquals("下载", initial.source)
        store.save(listOf(rule))

        // Simulate a fresh process's in-memory registry before reopening settings.
        SourceRules.replace(emptyList())
        assertEquals("下载", row(original).source)
        val reopened = SourceRuleStore(context)
        assertEquals(listOf(rule.id), reopened.load().map { it.id })
        val added = row(original, old = initial, now = 2000)
        assertEquals("测试云盘", added.source)
        assertEquals(55, added.confidence)
        assertEquals(initial.seen, added.seen)
        assertEquals(initial.baseline, added.baseline)
        assertEquals(initial.identity, added.identity)
        assertEquals(initial.modified, added.modified)
        assertEquals(initial.size, added.size)

        reopened.save(listOf(rule.copy(label = "自定义网盘")))
        val renamed = row(original, old = added, now = 3000)
        assertEquals("自定义网盘", renamed.source)
        assertEquals(55, renamed.confidence)

        reopened.save(emptyList())
        val removed = row(original, old = renamed, now = 4000)
        assertEquals("下载", removed.source)
        assertEquals(35, removed.confidence)
        assertTrue(SourceRuleStore(context).load().isEmpty())
        assertEquals(initial.seen, removed.seen)
        assertEquals(initial.baseline, removed.baseline)
        assertArrayEquals(bytes, original.readBytes())
        assertEquals(modified, original.lastModified())
    }

    @Test fun ownerEvidenceBeatsDirectoryGuessAndPackageMatchesExactly() {
        val original = file("Download/Team/file.pdf")
        val ownerRule = SourceRule("rule-owner", "自定义写入者", packageName = "com.example.writer")
        store.save(listOf(rule, ownerRule))
        val matched = row(original, owner = "com.example.writer")
        assertEquals("自定义写入者", matched.source)
        assertEquals(95, matched.confidence)

        val builtIn = row(original, owner = "com.openai.chatgpt")
        assertEquals("ChatGPT", builtIn.source)
        assertEquals(95, builtIn.confidence)

        val notAnExactPackage = SourceRules.matchPackage("com.example.writer.extra")
        assertNull(notAnExactPackage)
        assertEquals("测试云盘", row(original).source)

        // MediaStore may omit the owner on subsequent lookups. A directory
        // guess must not erase an already confirmed built-in attribution.
        val inherited = row(original, old = builtIn, now = 6000)
        assertEquals("ChatGPT", inherited.source)
        assertEquals(95, inherited.confidence)
        assertEquals(builtIn.seen, inherited.seen)
    }

    @Test fun customDirectoriesDoNotOverreachIntoPrefixesFilenamesOrMountNames() {
        val exact = file("Download/Team/sub/report.pdf")
        val adjacent = file("Download/Teamwork/report.pdf")
        val nameOnly = file("Download/Team.pdf")
        val disguisedMount = temp.newFolder("Download", "Team", "primary").canonicalFile
        val unrelated = File(disguisedMount, "document.pdf").apply { writeText("sample") }
        store.save(listOf(rule))
        assertEquals("测试云盘", row(exact).source)
        assertEquals("下载", row(adjacent).source)
        assertEquals("下载", row(nameOnly).source)
        val isolated = FileFacts.entry(unrelated, disguisedMount.path, false, 4, 50, "test:43", 1000)
        assertEquals("未知", isolated.source)
        assertFalse(isolated.hidden)
    }


    @Test fun packageRenameAndDeletionUsePersistedOwnerEvidenceWithoutInventingNewOwner() {
        val original = file("Download/Team/file.pdf")
        val ownerRule = SourceRule("rule-owner", "自定义写入者", packageName = "com.example.writer")
        store.save(listOf(rule, ownerRule))
        val matched = row(original, owner = "com.example.writer").copy(id = 900L, baseline = true)
        assertEquals("自定义写入者", matched.source)
        // Owner provenance survives a restart and allows edits to relabel rows
        // even if MediaStore no longer supplies the owner with this observation.
        store.save(listOf(rule, ownerRule.copy(label = "新的云盘名称")))
        val reclassified = FileFacts.reclassify(matched)
        assertEquals("新的云盘名称", reclassified.source)
        assertEquals(95, reclassified.confidence)
        assertEquals(matched.copy(source = reclassified.source, evidence = reclassified.evidence,
            confidence = reclassified.confidence), reclassified)
        assertEquals("新的云盘名称", row(original, old = matched, now = 2000).source)

        store.save(listOf(rule))
        val removed = FileFacts.reclassify(reclassified)
        assertEquals("com.example.writer", removed.source)
        assertEquals(95, removed.confidence)
        assertEquals(matched.id, removed.id)
        assertEquals(matched.baseline, removed.baseline)
        assertEquals(matched.seen, removed.seen)

        // The old database stored a display label, not a package. Do not
        // infer the original package from it or replace it with a path guess.
        val legacy = matched.copy(source = "浏览器", evidence = "媒体库登记的写入应用")
        assertEquals(legacy, FileFacts.reclassify(legacy))
    }

    @Test fun invalidEditDoesNotReplaceExistingPersistedOrRuntimeRules() {
        val original = file("Download/Team/报告.pdf")
        store.save(listOf(rule))
        assertThrows(IllegalArgumentException::class.java) {
            store.save(listOf(rule.copy(directory = "../Team")))
        }
        assertEquals("测试云盘", row(original).source)
        SourceRules.replace(emptyList())
        val persisted = SourceRuleStore(context).load()
        assertEquals(listOf(rule.id), persisted.map { it.id })
        assertEquals("测试云盘", row(original).source)
    }
}
