package com.wangfind.android.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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
import com.wangfind.android.model.Page
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AdaptiveTabsTest {
    @get:Rule val compose = createComposeRule()

    private val tab = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
    private val files = designData(Page.FILES)
    private val requests = mutableListOf<Action>()

    private fun title(name: String) = compose.onNode(tab and hasText(name))
    private fun close(name: String) = compose.onNodeWithContentDescription("关闭标签 $name")

    @Test fun twoCrowdedNamesAreReadableAndAllSixTargetsRemainIndependent() {
        val size = Viewport(320, 640, 200)
        compose.setContent { RenderViewport(size) { WangFindApp(files) { requests += it } } }
        val frame = compose.onNodeWithTag("wf-controlled-viewport").fetchSemanticsNode().boundsInRoot
        val minimum = 48f * frame.width / size.width
        val targets = mutableListOf<SemanticsNodeInteraction>()
        for (name in listOf("Download", "Documents")) {
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNode(hasText(name) and hasAnyAncestor(tab), useUnmergedTree = true)
                .assertIsDisplayed().performSemanticsAction(SemanticsActions.GetTextLayoutResult) { read ->
                    assertTrue(read(layouts))
                }
            assertEquals(1, layouts.single().lineCount)
            assertFalse("Ellipsized tab $name", layouts.single().isLineEllipsized(0))
            targets += title(name)
            targets += close(name)
        }
        targets += compose.onNodeWithContentDescription("全部标签页")
        targets += compose.onNodeWithContentDescription("添加标签页")
        val areas = targets.map { it.assertIsDisplayed().assertHasClickAction().fetchSemanticsNode().touchBoundsInRoot }
        areas.forEachIndexed { i, area ->
            assertTrue("Small target $i", minOf(area.width, area.height) + 1 >= minimum)
            assertTrue("Clipped target $i", area.left >= frame.left - 1 && area.right <= frame.right + 1 &&
                area.top >= frame.top - 1 && area.bottom <= frame.bottom + 1)
            for (other in areas.take(i)) {
                val width = minOf(area.right, other.right) - maxOf(area.left, other.left)
                val height = minOf(area.bottom, other.bottom) - maxOf(area.top, other.top)
                assertTrue("Overlapping targets $i", width <= 1 || height <= 1)
            }
        }
        title("Download").assertIsSelected()
        title("Documents").performTouchInput { click() }
        close("Documents").performTouchInput { click() }
        close("Download").performTouchInput { click() }
        compose.onNodeWithContentDescription("添加标签页").performTouchInput { click() }
        compose.runOnIdle {
            assertEquals(listOf(Action.Tab(1), Action.Tab(1, true), Action.Tab(0, true), Action.AddTab), requests)
        }
    }

    @Test fun shortWindowsKeepAOneRowSwipeAndFullPathChooser() {
        var size by mutableStateOf(Viewport(720, 360, 200))
        compose.setContent { key(size) { RenderViewport(size) { WangFindApp(files) { requests += it } } } }
        for (viewport in listOf(size, Viewport(320, 410, 200))) {
            compose.runOnIdle { size = viewport }
            val chooser = compose.onNodeWithContentDescription("全部标签页").assertIsDisplayed()
            val add = compose.onNodeWithContentDescription("添加标签页").assertIsDisplayed()
            val top = close("Download").assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
            assertEquals(top, chooser.fetchSemanticsNode().boundsInRoot.top, 1f)
            assertEquals(top, add.fetchSemanticsNode().boundsInRoot.top, 1f)
            compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange) and
                hasAnyDescendant(hasContentDescription("关闭标签 Download")))
                .performTouchInput { swipeLeft() }
            title("Documents").assertIsDisplayed().performTouchInput { click() }
            close("Documents").assertIsDisplayed().performTouchInput { click() }
            chooser.performClick()
            compose.onNodeWithText(files.tabs.first()).performScrollTo().assertIsDisplayed().performClick()
            compose.runOnIdle {
                assertEquals(listOf(Action.Tab(1), Action.Tab(1, true), Action.Tab(0)), requests)
                requests.clear()
            }
        }
    }

    @Test fun shortNamesStaySideBySideAndSingleTabOrPickerKeepsTheStripHidden() {
        val paths = listOf("/synthetic/A", "/synthetic/B")
        var scene by mutableStateOf(files.copy(tabs = paths, path = paths[1], tab = 1))
        compose.setContent {
            RenderViewport(Viewport(320, 640, 200)) { WangFindApp(scene) { requests += it } }
        }
        val first = title("A").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val second = title("B").assertIsDisplayed().assertIsSelected().fetchSemanticsNode().boundsInRoot
        assertEquals(first.top, second.top, 1f)
        assertTrue(first.right <= second.left)
        compose.onNodeWithContentDescription("全部标签页").assertDoesNotExist()
        for (sample in listOf(files.copy(tabs = listOf(files.path)), files.copy(picking = true))) {
            compose.runOnIdle { scene = sample }
            title("Download").assertDoesNotExist()
            title("Documents").assertDoesNotExist()
            close("Download").assertDoesNotExist()
            compose.onNodeWithContentDescription("添加标签页").assertDoesNotExist()
        }
    }
}
