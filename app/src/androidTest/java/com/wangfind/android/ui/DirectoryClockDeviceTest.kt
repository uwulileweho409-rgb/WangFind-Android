package com.wangfind.android.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangfind.android.model.Page
import com.wangfind.android.model.Sort
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DirectoryClockDeviceTest {
    @get:Rule val compose = createComposeRule()

    @Test fun modificationIsNamedForBothDirectoryOrdersAndSurvivesResizing() {
        val day = LocalDate.of(2021, 1, 22)
        fun noon(date: LocalDate) = date.atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val files = designData(Page.FILES)
        val item = files.items.first { !it.dir }.copy(
            path = files.path + "/论文.pdf", name = "论文.pdf", size = 602,
            added = noon(day), modified = noon(day.minusDays(8)), seen = noon(day.plusDays(1)),
        )
        val base = files.copy(items = listOf(item), tabs = listOf(files.path), favorites = emptyList())
        var scene by mutableStateOf(base)
        var viewport by mutableStateOf(Viewport(393, 786))
        compose.setContent { RenderViewport(viewport) { WangFindApp(scene) {} } }
        for (target in listOf(viewport, Viewport(320, 640), Viewport(320, 640, 200))) {
            for (grid in listOf(false, true)) for (order in listOf(Sort.NEWEST, Sort.NAME)) {
                compose.runOnIdle { viewport = target; scene = base.copy(grid = grid, sort = order) }
                val layouts = mutableListOf<TextLayoutResult>()
                compose.onNodeWithText("602 B", substring = true, useUnmergedTree = true).assertIsDisplayed()
                    .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { read -> assertTrue(read(layouts)) }
                val label = layouts.single()
                val text = label.layoutInput.text.text
                assertTrue(text, text.contains("修改 2021-01-14"))
                assertFalse(text, text.contains("2021-01-22"))
                assertFalse(text, label.hasVisualOverflow || (0 until label.lineCount).any { label.isLineEllipsized(it) })
                compose.onNodeWithContentDescription("${item.name} 的更多操作").assertIsDisplayed().assertHasClickAction()
                if (target.fontPercent == 200 && order == Sort.NEWEST && captureOption("wfCapture") == "true") {
                    val mode = if (grid) "grid" else "list"
                    compose.saveViewport("directory-modified-$mode-f200")
                }
            }
        }
    }
}
