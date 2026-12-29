package com.wangfind.android.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangfind.android.model.Action
import com.wangfind.android.model.Entry
import com.wangfind.android.model.MatchHints
import com.wangfind.android.model.Op
import com.wangfind.android.model.Page
import com.wangfind.android.model.ThemeMode
import com.wangfind.android.model.UiState
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ParentPathDeviceTest {
    @get:Rule val compose = createComposeRule()
    private val root = "/synthetic"
    private val directory = "Download/2026 年课程归档/资料与参考文献/期末答辩附件"
    private val first = Entry(
        "$root/$directory/论文.pdf", "论文.pdf", root = root,
        ext = "pdf", size = 602, source = "下载", kind = "文档",
    )
    private val repeated = "毕业设计/2026 年春季学期/成果展示与答辩准备/实验室汇总/提交材料/文献附件"
    private fun copyOn(volume: String) = first.copy(
        path = "$volume/$repeated/参考资料.pdf", root = volume, name = "参考资料.pdf",
    )
    private val rows = listOf(first, copyOn(root), copyOn("/card"))
    private val search = UiState(
        page = Page.SEARCH, query = "path:附件", granted = true, items = rows,
        roots = mapOf(root to "内部存储", "/card" to "存储卡"),
        hints = rows.associate { entry ->
            val start = entry.path.indexOf("附件")
            entry.path to MatchHints(pathRanges = listOf(start..start + 1))
        },
    )

    @Test fun bothThemesPreserveCompleteLocationAndOpenTheRightCopy() {
        var mode by mutableStateOf(ThemeMode.LIGHT)
        val actions = mutableListOf<Action>()
        compose.setContent {
            RenderViewport(Viewport(393, 786)) { WangFindApp(search.copy(theme = mode)) { actions += it } }
        }
        val firstCopy = "内部存储 / $repeated"
        val secondCopy = "存储卡 / $repeated"
        for (theme in listOf(ThemeMode.LIGHT, ThemeMode.DARK)) {
            compose.runOnIdle { mode = theme }
            for (label in listOf(directory, firstCopy, secondCopy)) {
                compose.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
            }
            if (captureOption("wfCapture") == "true") {
                val name = if (theme == ThemeMode.LIGHT) "light" else "dark"
                compose.saveViewport("matrix-extra-parent-path-$name")
            }
        }
        val subject = "${rows.last().name}，$secondCopy"
        compose.onNodeWithContentDescription("$subject 的更多操作").assertIsDisplayed()
        compose.onNodeWithContentDescription("定位 $subject").assertIsDisplayed().performClick()
        compose.onNodeWithText(firstCopy).performClick()
        compose.runOnIdle {
            assertEquals(listOf(Action.Do(Op.LOCATE, listOf(rows.last())), Action.Do(Op.OPEN, listOf(rows[1]))), actions)
        }
    }

    @Test fun visibleLeafKeepsItsHighlightAndNeverReportsFalseCharacterOffsets() {
        var size by mutableStateOf(Viewport(393, 786))
        var mode by mutableStateOf(ThemeMode.LIGHT)
        compose.setContent {
            RenderViewport(size) {
                WangFindApp(search.copy(theme = mode, items = listOf(first))) {}
            }
        }
        fun path() = compose.onNodeWithText(directory, useUnmergedTree = true).assertIsDisplayed()
        for (theme in listOf(ThemeMode.LIGHT, ThemeMode.DARK)) {
            compose.runOnIdle { mode = theme }
            path().performSemanticsAction(SemanticsActions.GetTextLayoutResult) { read ->
                assertFalse("Do not expose shortened offsets into the complete path", read(mutableListOf()))
            }
            val expected = if (theme == ThemeMode.LIGHT) ColorTokens.day else ColorTokens.night
            val pixels = compose.pixelsOf(path()).toPixelMap()
            var highlighted = 0
            for (y in 0 until pixels.height) for (x in 0 until pixels.width) {
                if (pixels[x, y].toArgb() == expected.primaryContainer.toArgb()) highlighted++
            }
            assertTrue("Missing terminal match in $theme", highlighted > 20)
        }
        compose.runOnIdle { size = Viewport(960, 600) }
        val layouts = mutableListOf<TextLayoutResult>()
        path().performSemanticsAction(SemanticsActions.GetTextLayoutResult) { read -> assertTrue(read(layouts)) }
        val full = layouts.single()
        assertEquals(directory, full.layoutInput.text.text)
        assertFalse(full.hasVisualOverflow)
        assertFalse(full.isLineEllipsized(0))
    }
}
