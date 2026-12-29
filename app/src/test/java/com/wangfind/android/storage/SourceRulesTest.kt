package com.wangfind.android.storage

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class SourceRulesTest {
    private var previous: List<SourceRule> = emptyList()

    @Before fun isolate() {
        previous = SourceRules.snapshot()
        SourceRules.replace(emptyList())
    }

    @After fun restore() = SourceRules.replace(previous)

    private fun rule(id: String, pkg: String = "", dir: String = "", label: String = id, icon: String = "") =
        SourceRule(id, label, pkg, dir, icon)

    private fun rejected(rules: List<SourceRule>) {
        try {
            SourceRules.replace(rules)
            fail("Invalid rules must not be accepted")
        } catch (_: IllegalArgumentException) {
            // Expected validation failure, without mutating active rules.
        }
    }

    @Test fun packageMatchingIsExactAndConfirmed() {
        SourceRules.replace(listOf(rule("厂商应用", " COM.Example.App ")))
        val attributed = requireNotNull(SourceRules.matchPackage("com.example.app"))
        assertEquals("厂商应用", attributed.source)
        assertEquals(95, attributed.confidence)
        assertTrue(attributed.reason.contains("媒体库"))
        assertNull(SourceRules.matchPackage("com.example.app.other"))
        assertNull(SourceRules.matchPackage(null))
        assertEquals("com.example.app", SourceRules.snapshot().single().packageName)
        SourceRules.replace(listOf(rule("系统", "android"), rule("超长边界", "a." + "b".repeat(253))))
        assertEquals("系统", SourceRules.matchPackage("android")?.source)
        assertEquals("超长边界", SourceRules.matchPackage("a." + "b".repeat(253))?.source)
    }

    @Test fun nestedDirectoryIsLiteralSpecificAndComponentBounded() {
        SourceRules.replace(listOf(
            rule("应用", dir = "/Download/Example/"),
            rule("附件", dir = "Download/exAMPle/Files"),
            rule("路径有特殊字符", dir = "Download/[tag].App"),
        ))
        assertEquals("附件", SourceRules.matchDirectory("/download/EXAMPLE/files/abc")?.source)
        assertEquals("应用", SourceRules.matchDirectory("Download/Example")?.source)
        assertEquals("应用", SourceRules.matchDirectory("Download/Example/Files2")?.source)
        assertNull(SourceRules.matchDirectory("/Download/Examples"))
        assertNull(SourceRules.matchDirectory("Other/Download/Example"))
        assertNull(SourceRules.matchDirectory("Download/Example/../secret"))
        assertEquals("路径有特殊字符", SourceRules.matchDirectory("/Download/[tag].App")?.source)
        assertNull(SourceRules.matchDirectory("/Download/tag.App"))
        assertEquals(55, SourceRules.matchDirectory("Download/Example")?.confidence)
        assertTrue(SourceRules.matchDirectory("Download/Example")?.reason?.contains("推测") == true)
    }

    @Test fun multipleLabelsMayGroupDifferentSelectorsAndBothKindsCanBeSupplied() {
        SourceRules.replace(listOf(rule("first", "com.example.app", "Download/Example", "应用", "📄"),
            rule("second", "com.example.pro", label = "应用")))
        assertEquals("应用", SourceRules.matchPackage("com.example.app")?.source)
        assertEquals("应用", SourceRules.matchPackage("com.example.pro")?.source)
        assertEquals("应用", SourceRules.matchDirectory("Download/Example/a")?.source)
        assertEquals("📄", SourceRules.snapshot().first().icon)
    }

    @Test fun rejectedReplacementPreservesWholePreviousSnapshot() {
        SourceRules.replace(listOf(rule("a", "com.example")))
        val current = SourceRules.snapshot()
        listOf(
            listOf(rule("no-selectors")),
            listOf(rule("")),
            listOf(rule("a", "com.example", label = "全部")),
            listOf(rule("a", "bad/package")),
            listOf(rule("a", "foo")),
            listOf(rule("a", "a." + "b".repeat(254))),
            listOf(rule("a", ".bad")),
            listOf(rule("a", "com..example")),
            listOf(rule("a", "com.example"), rule("a", "com.example2")),
            listOf(rule("a", "com.example"), rule("b", "COM.EXAMPLE")),
            listOf(rule("a", dir = "/Download/Example/"), rule("b", dir = "download/example")),
            listOf(rule("a", dir = "Download")),
            listOf(rule("a", dir = "下载")),
            listOf(rule("a", dir = "/")),
            listOf(rule("a", dir = "Download/../Other")),
            listOf(rule("a", dir = "Download/./App")),
            listOf(rule("a", dir = "Download/*")),
            listOf(rule("a", dir = "Download//Example")),
            listOf(rule("a", dir = "/storage/emulated/0/Download/App")),
            listOf(rule("a", dir = "/storage/AABB-CCDD/Download/App")),
            listOf(rule("a", "com.example", label = "a\nb")),
            listOf(rule("a", "com.example", label = "a\u202eb")),
            listOf(rule("a", "com.example", label = "a".repeat(SourceRules.MAX_LABEL_LENGTH + 1))),
        ).forEach {
            rejected(it)
            assertSame(current, SourceRules.snapshot())
            assertEquals("a", SourceRules.matchPackage("com.example")?.source)
        }
    }

    @Test fun snapshotsDoNotChangeWhenCallerListMutatesOrRulesAreEditedAndDeleted() {
        val draft = mutableListOf(rule("a", "com.old", "Download/Old"))
        SourceRules.replace(draft)
        val old = SourceRules.snapshot()
        SourceRules.replace(draft.toList())
        assertSame(old, SourceRules.snapshot())
        draft.clear()
        assertEquals(1, old.size)
        SourceRules.replace(listOf(rule("a", "com.new", "Download/New", "edited")))
        assertEquals("a", SourceRules.matchPackage("com.old", old)?.source)
        assertEquals("a", SourceRules.matchDirectory("Download/Old", old)?.source)
        assertNull(SourceRules.matchPackage("com.old"))
        assertEquals("edited", SourceRules.matchPackage("com.new")?.source)
        SourceRules.replace(emptyList())
        assertNull(SourceRules.matchPackage("com.new"))
        assertNull(SourceRules.matchDirectory("Download/New"))
        assertEquals("a", SourceRules.matchPackage("com.old", old)?.source)
    }
}
