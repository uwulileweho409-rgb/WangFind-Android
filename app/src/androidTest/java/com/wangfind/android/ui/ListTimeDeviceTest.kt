package com.wangfind.android.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Filter
import com.wangfind.android.model.MatchHints
import com.wangfind.android.model.Page
import com.wangfind.android.model.Sort
import com.wangfind.android.model.UiState
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ListTimeDeviceTest {
    @get:Rule val compose = createComposeRule()

    private val day = LocalDate.of(2021, 1, 22)
    private fun noon(date: LocalDate) = date.atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    private val pdf = Entry(
        "/synthetic/Download/论文.pdf", "论文.pdf", root = "/synthetic", size = 602,
        kind = "文档", ext = "pdf", source = "下载", modified = noon(day.minusDays(8)),
        added = noon(day), seen = noon(day.plusDays(1)),
    )
    private val search = UiState(
        page = Page.SEARCH, query = "论文", granted = true, roots = mapOf(pdf.root to "内部存储"),
        filter = Filter().calendarRange(day, day), items = listOf(pdf),
    )

    private fun checkDetail(
        expected: String, absent: String, size: String = "602 B", source: String = "下载",
        marks: List<String> = emptyList(),
    ): Float {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(size, substring = true, useUnmergedTree = true).assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { read -> assertTrue(read(layouts)) }
        val result = layouts.single()
        val label = result.layoutInput.text.text
        assertTrue(label, label.contains(source) && label.contains(expected))
        assertFalse(label, label.contains(absent))
        assertFalse(label, result.hasVisualOverflow)
        assertFalse(label, (0 until result.lineCount).any { result.isLineEllipsized(it) })
        assertEquals(marks, result.layoutInput.text.spanStyles.map { label.substring(it.start, it.end) })
        for (piece in listOf(source, size) + expected.split(' ')) {
            val start = label.indexOf(piece)
            assertTrue(label, start >= 0)
            assertEquals("Split $piece in $label", result.getLineForOffset(start),
                result.getLineForOffset(start + piece.lastIndex))
        }
        for (line in 0 until result.lineCount) {
            assertFalse(label, label.substring(result.getLineStart(line)).trimStart().startsWith('·'))
        }
        return compose.onNodeWithText(pdf.name).assertIsDisplayed().fetchSemanticsNode().boundsInRoot.height
    }

    @Test fun sortingSwitchesTheVisibleDateWithoutMovingTheFilteredRow() {
        var scene by mutableStateOf(search)
        compose.setContent { RenderViewport(Viewport(393, 786)) { WangFindApp(scene) {} } }
        val height = checkDetail("2021-01-22", "2021-01-14")
        compose.runOnIdle { scene = scene.copy(sort = Sort.MODIFIED) }
        assertEquals(height, checkDetail("修改 2021-01-14", "2021-01-22"), 1f)
        compose.runOnIdle { scene = scene.copy(sort = Sort.NEWEST) }
        assertEquals(height, checkDetail("2021-01-22", "2021-01-14"), 1f)
        compose.onNodeWithContentDescription("定位 ${pdf.name}").assertIsDisplayed()
        compose.onNodeWithContentDescription("${pdf.name} 的更多操作").assertIsDisplayed()
    }

    @Test fun discoveryFallbackIsLabelledAtDoubleFontSize() {
        val scene = search.copy(filter = Filter(), items = listOf(pdf.copy(added = 0)))
        compose.setContent { RenderViewport(Viewport(320, 640, 200)) { WangFindApp(scene) {} } }
        checkDetail("发现 2021-01-23", "2021-01-14")
    }

    @Test fun narrowDatesStayVisibleWithLongerEvidenceAndDiscoveryLabels() {
        var viewport by mutableStateOf(Viewport(320, 640))
        var scene by mutableStateOf(search)
        compose.setContent { RenderViewport(viewport) { WangFindApp(scene) {} } }
        checkDetail("2021-01-22", "2021-01-14")
        compose.runOnIdle { scene = search.copy(sort = Sort.MODIFIED) }
        checkDetail("修改 2021-01-14", "2021-01-22")
        val mixed = pdf.copy(source = "微信", size = 1_363_148)
        compose.runOnIdle {
            scene = search.copy(
                filter = Filter(), sort = Sort.MODIFIED, query = "lw source:微信", items = listOf(mixed),
                hints = mapOf(mixed.path to MatchHints(
                    nameRanges = listOf(0..1), reason = "拼音首字母", sourceMatched = true,
                )),
            )
        }
        checkDetail("修改 2021-01-14", "2021-01-22", "1.3 MB", "微信", listOf("微信"))
        if (captureOption("wfCapture") == "true") compose.saveViewport("narrow-date-mixed")
        compose.runOnIdle {
            viewport = Viewport(320, 640, 200)
            scene = search.copy(filter = Filter(), items = listOf(mixed.copy(added = 0, source = "未知")))
        }
        checkDetail("发现 2021-01-23", "2021-01-14", "1.3 MB", "来源未知")
        val locate = compose.onNodeWithContentDescription("定位 ${pdf.name}").assertIsDisplayed()
        val menu = compose.onNodeWithContentDescription("${pdf.name} 的更多操作").assertIsDisplayed()
        val first = locate.fetchSemanticsNode().touchBoundsInRoot
        val second = menu.fetchSemanticsNode().touchBoundsInRoot
        assertTrue(first.bottom <= second.top + 1 || first.right <= second.left + 1)
        if (captureOption("wfCapture") == "true") compose.saveViewport("narrow-date-unknown-f200")
    }
}
