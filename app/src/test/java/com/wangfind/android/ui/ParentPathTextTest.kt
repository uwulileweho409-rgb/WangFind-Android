package com.wangfind.android.ui

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import com.wangfind.android.model.Entry
import com.wangfind.android.model.MatchHints
import com.wangfind.android.model.Page
import org.junit.Assert.*
import org.junit.Test

class ParentPathTextTest {
    private val roots = mapOf("/main" to "内部存储", "/card" to "存储卡")
    private fun file(folder: String, root: String = "/main") =
        Entry("$root/$folder/论文.pdf", "论文.pdf", root = root)

    private fun preview(item: Entry, location: LocationLabel?): String {
        val label = item.parentLabel(null, location).value
        val prefix = parentPrefixToKeep(label, item.root, location) ?: return label
        return compactParent(AnnotatedString(label), prefix) { it.text } ?: label
    }

    @Test fun ordinaryPathTriesWholeDirectoriesOnlyAndStopsAfterTwoAttempts() {
        val full = AnnotatedString("Download/同一份很长的父目录/新位置")
        val candidates = mutableListOf<String>()
        val kept = compactParent(full, 0) {
            candidates += it.text
            it.takeIf { candidates.size == 2 }
        }
        assertEquals(listOf("Download/…/新位置", "…/新位置"), candidates)
        assertEquals("…/新位置", kept?.text)
        assertNull(compactParent<String>(full, 0) { null })
        assertNull(parentPrefixToKeep("Download", "/main", null))
        assertNull(parentPrefixToKeep("Download/⟨U+202E⟩/目录", "/main", null))
        assertNull(parentPrefixToKeep("/unexpected/目录/下载", "/main", null))
    }

    @Test fun retainedMatchesFollowTheDisplayedUtf16OffsetsAndMiddleMatchesAreNeverDropped() {
        val path = "下载/共享资料/😀论文"
        fun marked(part: String) = buildAnnotatedString {
            append(path)
            val start = path.indexOf(part)
            addStyle(SpanStyle(fontWeight = FontWeight.Bold), start, start + part.length)
        }
        for (part in listOf("下载", "😀论文")) {
            val result = requireNotNull(compactParent(marked(part), 0) { it })
            assertEquals("下载/…/😀论文", result.text)
            val span = result.spanStyles.single()
            assertEquals(part, result.text.substring(span.start, span.end))
            assertEquals(FontWeight.Bold, span.item.fontWeight)
        }
        assertNull(compactParent<String>(marked("共享资料"), 0) { error("Lost a middle match") })
        assertNull(compactParent<String>(marked("下载"), 0) {
            assertTrue(it.text.startsWith("下载/"))
            null
        })
    }

    @Test fun twoNamesKeepDifferentParentsAndRestoreAnExplicitAncestorMatch() {
        val entries = listOf(file("课程/甲班/实验文档/附件"), file("课程/乙班/实验文档/附件"))
        val labels = distinctLocations(Page.SEARCH, entries, roots)
        assertEquals(listOf("甲班/…/附件", "乙班/…/附件"), entries.map { preview(it, labels[it.path]) })
        val a = entries.first()
        val restored = a.parentLabel(MatchHints(pathRanges = listOf(6..7)), labels[a.path])
        assertEquals("课程", restored.value.substring(restored.ranges.single()))
        assertNull(parentPrefixToKeep(restored.value, a.root, labels[a.path]))
    }

    @Test fun differentVolumesKeepUniqueAliasesOrActualRootsWhenAliasesCoincide() {
        val entries = roots.keys.map { file("资料/课程/附件", it) }
        fun compare(volumes: Map<String, String>): List<String> {
            val labels = distinctLocations(Page.HOME, entries, volumes)
            return entries.map { preview(it, labels[it.path]) }
        }
        assertEquals(listOf("内部存储 / …/附件", "存储卡 / …/附件"), compare(roots))
        assertEquals(listOf("/main/…/附件", "/card/…/附件"), compare(roots.mapValues { "USB" }))
    }

    @Test fun thirdResultCannotHideASecondDifferenceBehindTheSameFirstAndLastFolder() {
        val a = file("甲/上学期/附件")
        val b = file("甲/下学期/附件")
        for (third in listOf(file("乙/上学期/附件"), file("甲/上学期/附件", "/card"))) {
            val group = listOf(a, b, third)
            val labels = distinctLocations(Page.SEARCH, group, roots)
            for (item in group) {
                val label = item.parentLabel(null, labels[item.path]).value
                assertNull(parentPrefixToKeep(label, item.root, labels[item.path]))
            }
        }
    }
}
