package com.wangfind.android.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangfind.android.model.Action
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Page
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DirectoryTabDeviceTest {
    @get:Rule val compose = createComposeRule()
    private val base = designData(Page.FILES)
    private val tab = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)

    private fun verifyTitle(name: String, size: Viewport) {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNode(hasText(name) and hasAnyAncestor(tab), useUnmergedTree = true)
            .assertIsDisplayed().performSemanticsAction(SemanticsActions.GetTextLayoutResult) { read ->
                assertTrue(read(layouts))
            }
        val layout = layouts.single()
        assertEquals(name, layout.layoutInput.text.text)
        assertEquals(1, layout.lineCount)
        assertFalse("$name at $size", layout.hasVisualOverflow || layout.isLineEllipsized(0))
        val title = compose.onNode(tab and hasText(name)).assertHasClickAction().fetchSemanticsNode().touchBoundsInRoot
        val close = compose.onNodeWithContentDescription("关闭标签 $name")
            .assertIsDisplayed().assertHasClickAction().fetchSemanticsNode().touchBoundsInRoot
        val screen = compose.onNodeWithTag("wf-controlled-viewport").fetchSemanticsNode().boundsInRoot
        val minimum = 48f * screen.width / size.width
        assertTrue(title.right <= close.left + 1)
        for (target in listOf(title, close)) {
            assertTrue(minOf(target.width, target.height) + 1 >= minimum)
            assertTrue(target.left >= screen.left - 1 && target.right <= screen.right + 1)
        }
    }

    @Test fun bothWordsStayWholeAcrossTheOldFourEmBoundaryAndBack() {
        var size by mutableStateOf(Viewport(393, 786, 200))
        compose.setContent { RenderViewport(size) { WangFindApp(base) {} } }
        for (target in listOf(
            size, Viewport(411, 822, 200), Viewport(411, 822, 150), Viewport(393, 786, 150),
            Viewport(411, 822), Viewport(320, 640), Viewport(393, 786, 200),
        )) {
            compose.runOnIdle { size = target }
            for (name in listOf("Download", "Documents")) verifyTitle(name, target)
            if (target.width == 411 && target.fontPercent == 200) {
                if (captureOption("wfCapture") == "true") compose.saveViewport("matrix-extra-tabs-411-f200")
                compose.onNodeWithContentDescription("全部标签页").assertIsDisplayed()
            }
            compose.onNodeWithContentDescription("添加标签页").assertIsDisplayed()
        }
    }

    @Test fun closingABackgroundTabDoesNotJumpBackToTheFirstPage() {
        val path = "/synthetic/B"
        val rows = List(110) { Entry("$path/row-$it.txt", "row-$it.txt", root = "/synthetic") }
        var scene by mutableStateOf(base.copy(
            roots = mapOf("/synthetic" to "内部存储"), path = path, items = rows,
            tabs = listOf("/synthetic/A", path), tab = 1, tabIds = listOf(21, 22),
        ))
        compose.setContent {
            RenderViewport(Viewport(393, 786)) {
                WangFindApp(scene) { action ->
                    if (action is Action.Tab && action.close) {
                        assertEquals(0, action.index)
                        scene = scene.copy(tabs = listOf(path), tab = 0, tabIds = listOf(22))
                    }
                }
            }
        }
        val close = compose.onNodeWithContentDescription("关闭标签 A")
        compose.runOnIdle { scene = scene.copy(selected = setOf(rows.first().path)) }
        close.assertDoesNotExist()
        compose.runOnIdle { scene = scene.copy(selected = emptySet()) }
        val grid = compose.onNodeWithTag("wangfind-content")
        grid.performScrollToIndex(85)
        fun offset(): Float {
            val row = compose.onNodeWithContentDescription("row-85.txt 的更多操作").assertIsDisplayed()
            return row.fetchSemanticsNode().boundsInRoot.top - grid.fetchSemanticsNode().boundsInRoot.top
        }
        val top = offset()
        close.assertIsDisplayed().performTouchInput { click() }
        close.assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf(path), scene.tabs) }
        assertEquals(top, offset(), 1f)
    }

    @Test fun sameNamedDirectoriesAndExactCopiesCanBeClosedIndependently() {
        val size = Viewport(320, 640, 200)
        val a = "/synthetic/A/资料"
        val b = "/synthetic/B/资料"
        var scene by mutableStateOf(base.copy(tabs = listOf(a, b), path = a))
        val actions = mutableListOf<Action>()
        compose.setContent { RenderViewport(size) { WangFindApp(scene) { actions += it } } }
        for (name in listOf("A/资料", "B/资料")) verifyTitle(name, size)
        compose.onNodeWithContentDescription("关闭标签 资料").assertDoesNotExist()
        if (captureOption("wfCapture") == "true") compose.saveViewport("matrix-extra-tabs-same-name-f200")
        compose.onNode(tab and hasText("A/资料")).assertIsSelected()
        compose.onNode(tab and hasText("B/资料")).performTouchInput { click() }
        compose.onNodeWithContentDescription("关闭标签 B/资料").performTouchInput { click() }
        compose.runOnIdle {
            assertEquals(listOf(Action.Tab(1), Action.Tab(1, true)), actions)
            actions.clear()
            scene = scene.copy(tabs = listOf(a, a), tab = 1)
        }
        for (name in listOf("1 · 资料", "2 · 资料")) verifyTitle(name, size)
        compose.onNode(tab and hasText("2 · 资料")).assertIsSelected()
        compose.onNodeWithContentDescription("关闭标签 1 · 资料").performTouchInput { click() }
        compose.onNodeWithContentDescription("关闭标签 2 · 资料").performTouchInput { click() }
        compose.runOnIdle { assertEquals(listOf(Action.Tab(0, true), Action.Tab(1, true)), actions) }
    }

    @Test fun collidingLongPrefixesKeepBothLocationsAndIndependentCloseActions() {
        val root = "毕业设计课程答辩完整材料汇总-"
        val names = listOf(root + "甲/资料", root + "乙/资料")
        val paths = names.map { "/synthetic/$it" }
        val scene = base.copy(tabs = paths, path = paths.first())
        val actions = mutableListOf<Action>()
        compose.setContent {
            RenderViewport(Viewport(320, 640, 200)) { WangFindApp(scene) { actions += it } }
        }
        for (name in names) {
            compose.onNode(tab and hasText(name)).assertIsDisplayed().assertHasClickAction()
            compose.onNode(hasText(name) and hasAnyAncestor(tab), useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { read ->
                    assertFalse("A shortened caption cannot expose full-name offsets", read(mutableListOf()))
                }
            compose.onNodeWithContentDescription("关闭标签 $name").assertIsDisplayed().assertHasClickAction()
        }
        compose.onNode(tab and hasText(names.first())).assertIsSelected()
        if (captureOption("wfCapture") == "true") compose.saveViewport("matrix-extra-tabs-colliding-f200")
        compose.onNode(tab and hasText(names.last())).performTouchInput { click() }
        compose.onNodeWithContentDescription("关闭标签 ${names.first()}").performTouchInput { click() }
        compose.runOnIdle { assertEquals(listOf(Action.Tab(1), Action.Tab(0, true)), actions) }
    }
}
