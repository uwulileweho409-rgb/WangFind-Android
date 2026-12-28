package com.wangfind.android.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangfind.android.model.Action
import com.wangfind.android.model.Page
import com.wangfind.android.model.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Geometry regressions from the fourth screenshot review. All content is synthetic. */
@RunWith(AndroidJUnit4::class)
class AdaptiveControlsTest {
    @get:Rule val compose = createComposeRule()

    private fun touch(target: SemanticsMatcher, viewport: Viewport): Rect {
        val screen = compose.onNodeWithTag("wf-controlled-viewport").fetchSemanticsNode().boundsInRoot
        val bounds = compose.onNode(target).assertIsDisplayed().assertIsEnabled()
            .assertHasClickAction().fetchSemanticsNode().touchBoundsInRoot
        val minimum = 48f * screen.width / viewport.width
        val width = minOf(screen.right, bounds.right) - maxOf(screen.left, bounds.left)
        val height = minOf(screen.bottom, bounds.bottom) - maxOf(screen.top, bounds.top)
        assertTrue("$viewport: $target, visible ${width}x$height", minOf(width, height) + 1f >= minimum)
        return bounds
    }

    @Test fun grantAndDeclineAreVisibleBeforeAnyScrollAtDoubleFontSize() {
        val screen = Viewport(320, 640, 200)
        val requests = mutableListOf<Action>()
        var picking by mutableStateOf(false)
        val start = designData(Page.HOME).copy(granted = false)
        compose.setContent {
            key(picking) {
                RenderViewport(screen) { WangFindApp(start.copy(picking = picking)) { requests += it } }
            }
        }
        for (picker in listOf(false, true)) {
            compose.runOnIdle { picking = picker }
            val grant = touch(hasText("授权访问文件"), screen)
            val decline = touch(hasText("暂不授权"), screen)
            assertTrue(grant.bottom <= decline.top + 1f)
            compose.onNodeWithText("仅存本机", substring = true).assertIsDisplayed()
            compose.onNodeWithText(start.items.first().name).assertDoesNotExist()
            compose.onNodeWithText("暂不授权").performClick()
            compose.onNodeWithText("授权访问文件").performClick()
        }
        compose.runOnIdle {
            assertEquals(listOf(Action.Back, Action.Grant, Action.Back, Action.Grant), requests)
        }
    }

    @Test fun searchActionsStayAnchoredWithoutStaleCountAtEveryFontScale() {
        val home = designData(Page.HOME)
        val ready = home.copy(page = Page.SEARCH, query = "b", items = home.items.take(1))
        var sample by mutableStateOf(ready)
        var scale by mutableStateOf(100)
        compose.setContent {
            key(scale) {
                RenderViewport(Viewport(393, 786, scale)) { WangFindApp(sample) {} }
            }
        }
        fun buttonTop() = compose.onNodeWithContentDescription("显示与选择")
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
        for (font in listOf(100, 130, 150, 200)) {
            compose.runOnIdle { scale = font; sample = ready }
            compose.onNodeWithText("共 1 项").assertIsDisplayed()
            val anchor = buttonTop()
            val top = compose.onNodeWithTag("wangfind-content").fetchSemanticsNode().boundsInRoot.top
            val inputHeight = compose.onNodeWithContentDescription("搜索文件")
                .fetchSemanticsNode().boundsInRoot.height
            if (font == 150 && captureOption("wfCapture") == "true") compose.saveViewport("search-latin-f150")
            // Isolate loading, script and stale-row transitions. Normal typing clears
            // old items, while a quiet refresh can temporarily keep the first page.
            val waiting = ready.copy(loading = true, items = emptyList())
            for (query in listOf("b", "毕业", "bǐyè · PDF", "论文_2025.7z")) {
                compose.runOnIdle { sample = waiting.copy(query = query) }
                compose.onNodeWithText("共 1 项", useUnmergedTree = true).assertDoesNotExist()
                compose.onNodeWithText("共 0 项", useUnmergedTree = true).assertDoesNotExist()
                if (query == "毕业" && font == 150 && captureOption("wfCapture") == "true")
                    compose.saveViewport("search-empty-cjk-f150")
                assertEquals("Empty input height f$font $query", inputHeight,
                    compose.onNodeWithContentDescription("搜索文件").fetchSemanticsNode().boundsInRoot.height, 1f)
                assertEquals("Empty loading f$font $query", anchor, buttonTop(), 1f)
                assertEquals("Empty list origin f$font $query", top,
                    compose.onNodeWithTag("wangfind-content").fetchSemanticsNode().boundsInRoot.top, 1f)
            }
            val pending = ready.copy(query = "毕业", loading = true)
            compose.runOnIdle { sample = pending }
            compose.onNodeWithText("共 1 项", useUnmergedTree = true).assertDoesNotExist()
            compose.onNodeWithText("共 0 项", useUnmergedTree = true).assertDoesNotExist()
            if (font == 150 && captureOption("wfCapture") == "true") compose.saveViewport("search-pending-f150")
            assertEquals("Latin and CJK input height f$font", inputHeight,
                compose.onNodeWithContentDescription("搜索文件").fetchSemanticsNode().boundsInRoot.height, 1f)
            assertEquals("Pending f$font", anchor, buttonTop(), 1f)
            assertEquals("List origin f$font", top,
                compose.onNodeWithTag("wangfind-content").fetchSemanticsNode().boundsInRoot.top, 1f)
            compose.runOnIdle { sample = pending.copy(loading = false, more = true) }
            compose.onNodeWithText("已加载 1 项").assertIsDisplayed()
            assertEquals("Paged f$font", anchor, buttonTop(), 1f)
            compose.runOnIdle { sample = pending.copy(loading = false) }
            compose.onNodeWithText("共 1 项").assertIsDisplayed()
            assertEquals("Complete f$font", anchor, buttonTop(), 1f)
        }
    }

    @Test fun largeTypeRetainsSeparateTouchTargetsAndUsesAvailableRowWidth() {
        val home = designData(Page.HOME).copy(theme = ThemeMode.DARK)
        val file = home.items.first()
        var size by mutableStateOf(Viewport(320, 640, 200))
        compose.setContent { key(size) { RenderViewport(size) { WangFindApp(home) {} } } }
        for (viewport in listOf(size, Viewport(600, 960, 130), Viewport(600, 960, 150), Viewport(960, 600, 150))) {
            compose.runOnIdle { size = viewport }
            val locate = touch(hasContentDescription("定位 ${file.name}"), viewport)
            val menu = touch(hasContentDescription("${file.name} 的更多操作"), viewport)
            if (viewport.width == 320) {
                assertTrue(locate.bottom <= menu.top + 1f)
                assertEquals(locate.center.x, menu.center.x, 1f)
            } else {
                assertTrue(locate.right <= menu.left + 1f)
                assertEquals(locate.center.y, menu.center.y, 1f)
            }
        }
    }

    @Test fun loadedCountAndRemainingRangeWrapAsWholePhrases() {
        val base = designData(Page.FILES)
        val template = base.items.first()
        val items = List(MAX_SELECTION) { index ->
            template.copy(name = "样例$index", path = "${base.path}/样例$index")
        }
        val sample = base.copy(more = true, items = items, selected = items.map { it.path }.toSet())
        compose.setContent { RenderViewport(Viewport(320, 640, 200)) { WangFindApp(sample) {} } }
        for (label in listOf("已选 $MAX_SELECTION 项", "已加载 $MAX_SELECTION 项", "尚有更多")) {
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { read -> assertTrue(read(layouts)) }
            assertEquals(label, 1, layouts.single().lineCount)
        }
        compose.onNodeWithText("选择范围").assertIsDisplayed().assertHasClickAction()
    }
}
