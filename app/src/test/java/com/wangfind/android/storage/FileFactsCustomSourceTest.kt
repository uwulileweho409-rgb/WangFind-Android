package com.wangfind.android.storage

import com.wangfind.android.model.Entry
import java.io.File
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class FileFactsCustomSourceTest {
    private val root = "/private/sdcard"
    private val file = File(root, "Download/Docs/sample.pdf")

    @After fun clearRules() {
        SourceRules.replace(emptyList())
        FileFacts.replaceVisibleAppLabels(emptyMap())
    }

    @Test fun verifiedOwnerAlwaysWinsAndCanUseCustomName() {
        SourceRules.replace(listOf(
            SourceRule("folder-rule", "目录规则", directory = "Download/Docs"),
            SourceRule("package-rule", "微信附件", packageName = "com.tencent.mm")
        ))
        assertEquals("目录规则", FileFacts.source("/Download/Docs", null).source)
        assertEquals(55, FileFacts.source("/Download/Docs", null).confidence)
        assertEquals("微信附件", FileFacts.source("/Download/Docs", "com.tencent.mm").source)
        assertEquals(95, FileFacts.source("/Download/Docs", "com.tencent.mm").confidence)
        assertEquals("浏览器", FileFacts.source("/Download/Docs", "com.android.chrome").source)
        assertEquals("com.example.unknown", FileFacts.source("/Download/Docs", "com.example.unknown").source)
    }

    @Test fun verifiedPackageSurvivesRenamingAndDeletingRuleWithoutFreshOwnerHint() {
        val firstRule = SourceRule("renameable-rule", "旧标签", packageName = "com.example.reader")
        SourceRules.replace(listOf(firstRule))
        val captured = FileFacts.entry(file, root, false, 7L, 45L, "1:22", 1000L,
            MediaHint(added = 999L, owner = "com.example.reader"))
        assertEquals("旧标签", captured.source)
        assertTrue(captured.evidence.contains("com.example.reader"))
        SourceRules.replace(listOf(firstRule.copy(label = "新标签")))
        val renamed = FileFacts.entry(file, root, false, 7L, 45L, "1:22", 1100L, old = captured)
        assertEquals("新标签", renamed.source)
        assertEquals(captured.evidence, renamed.evidence)
        assertEquals(captured.seen, renamed.seen)
        assertEquals(captured.added, renamed.added)

        SourceRules.replace(listOf(SourceRule("folder-rule", "目录猜测", directory = "Download/Docs")))
        val removed = FileFacts.reclassify(renamed)
        assertEquals("com.example.reader", removed.source)
        assertEquals(95, removed.confidence)
        assertEquals(renamed.copy(source = "com.example.reader"), removed)
    }

    @Test fun freshIdentityCannotInheritAnotherFilesOwner() {
        SourceRules.replace(listOf(SourceRule("folder-rule", "目录来源", directory = "Download/Docs")))
        val original = FileFacts.entry(file, root, false, 7L, 45L, "1:22", 1000L,
            MediaHint(owner = "com.example.reader"))
        val replacement = FileFacts.entry(file, root, false, 7L, 45L, "1:23", 1100L, old = original)
        assertEquals("目录来源", replacement.source)
        assertEquals(55, replacement.confidence)
    }

    @Test fun legacyOwnerWithoutPackageRemainsTrustworthyAndDoesNotInventNewOwner() {
        SourceRules.replace(listOf(SourceRule("folder-rule", "目录来源", directory = "Download/Docs")))
        val legacy = Entry(file.path, file.name, root = root, identity = "1:22",
            source = "浏览器", evidence = "媒体库登记的写入应用", confidence = 95)
        assertEquals(legacy, FileFacts.reclassify(legacy))
        val observed = FileFacts.entry(file, root, false, 7L, 45L, "1:22", 1000L,
            MediaHint(owner = "com.example.newowner"), old = legacy)
        assertEquals("com.example.newowner", observed.source)
        assertTrue(observed.evidence.contains("com.example.newowner"))
    }

    @Test fun immutableLabelsSnapshotAndFixedRulesClassifySameRowsAfterChanges() {
        val appLabels = mutableMapOf("com.example.reader" to "可见阅读器")
        FileFacts.replaceVisibleAppLabels(appLabels)
        val labelsSnapshot = FileFacts.visibleAppLabelsSnapshot()
        appLabels["com.example.reader"] = "未验证的新名称"
        assertEquals("可见阅读器", FileFacts.source("", "com.example.reader").source)
        val rule = SourceRule("source-rule", "持久标签", packageName = "com.example.reader")
        SourceRules.replace(listOf(rule))
        val ruleSnapshot = SourceRules.snapshot()
        val raw = FileFacts.entry(file, root, false, 7L, 45L, "1:22", 1000L,
            MediaHint(owner = "com.example.reader"))
        SourceRules.replace(emptyList())
        FileFacts.replaceVisibleAppLabels(emptyMap())
        assertEquals("com.example.reader", FileFacts.reclassify(raw).source)
        assertEquals("可见阅读器", FileFacts.reclassify(raw, emptyList(), labelsSnapshot).source)
        assertEquals("持久标签", FileFacts.reclassify(raw, ruleSnapshot, labelsSnapshot).source)
    }

    @Test fun strictRootBoundaryAvoidsMountNameAttribution() {
        SourceRules.replace(listOf(SourceRule("folder-rule", "目录来源", directory = "Download/Docs")))
        val mount = "/private/Download/Docs/volume"
        val fact = FileFacts.entry(File(mount, "sample.pdf"), mount, false, 1L, 1L, "1:1", 2L)
        assertEquals("未知", fact.source)
        assertEquals(fact, FileFacts.reclassify(fact))
        val outside = fact.copy(path = "$mount-sibling/Download/Docs/sample.pdf", root = mount)
        assertEquals(outside, FileFacts.reclassify(outside))
    }
}
