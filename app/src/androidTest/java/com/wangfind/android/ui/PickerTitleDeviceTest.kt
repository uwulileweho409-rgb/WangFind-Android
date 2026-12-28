package com.wangfind.android.ui

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangfind.android.model.Action
import kotlin.math.round
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PickerTitleDeviceTest {
    @get:Rule val compose = createComposeRule()

    @Test fun narrowPickerAtDoubleFont() = checkPicker(Viewport(320, 640, 200))
    @Test fun landscapePickerAtDoubleFont() = checkPicker(Viewport(640, 320, 200))

    // A fractional viewport density can expand 48 dp targets by a fraction of a pixel.
    // Check drawn bounds directly and compare touch boundaries at device-pixel precision.
    private fun Rect.pixels() = Rect(round(left), round(top), round(right), round(bottom))

    private fun checkPicker(size: Viewport) {
        val fixture = pickerRestrictions()
        val state = mutableStateOf(fixture)
        val requests = mutableListOf<Action>()
        compose.setContent {
            RenderViewport(size) {
                WangFindApp(state.value) { action ->
                    requests += action
                    if (action is Action.Select) state.value = fixture.copy(selected = action.paths)
                }
            }
        }
        val heading = compose.onNodeWithText("选择文件", useUnmergedTree = true).assertIsDisplayed()
        if (captureOption("wfCapture") == "true") compose.saveViewport("picker-title-${size.width}-f200")
        // The accessibility label stays complete even when the drawn title has been ellipsized.
        val layouts = mutableListOf<TextLayoutResult>()
        heading.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
        val layout = layouts.single()
        val title = heading.fetchSemanticsNode().boundsInRoot
        assertTrue(layout.lineCount in 1..2)
        assertFalse("Picker title ellipsized at $size", (0 until layout.lineCount).any(layout::isLineEllipsized))
        assertTrue("Clipped title at $size", layout.size.height <= title.height + 1f)
        val frame = compose.onNodeWithTag("wf-controlled-viewport").fetchSemanticsNode().boundsInRoot
        val targets = listOf("返回", "全局搜索", "刷新", "浏览选项").map { name ->
            val node = compose.onNodeWithContentDescription(name).assertIsDisplayed().assertHasClickAction()
            val target = node.assertIsEnabled().fetchSemanticsNode()
            val bounds = target.touchBoundsInRoot.intersect(frame)
            assertFalse("$name ${target.boundsInRoot} overlaps $title", target.boundsInRoot.overlaps(title))
            assertTrue("$name $bounds", minOf(bounds.width, bounds.height) + 1f >= 48f * frame.width / size.width)
            if (captureOption("wfCapture") == "true") println("WF_PICKER $size $name $title $bounds ${target.boundsInRoot}")
            assertFalse("$name $bounds overlaps $title", bounds.pixels().overlaps(title.pixels()))
            bounds.pixels()
        }
        targets.zipWithNext().forEach { (left, right) -> assertFalse(left.overlaps(right)) }
        compose.onNodeWithContentDescription("新建或导入").assertDoesNotExist()
        val file = fixture.items.first()
        compose.onNodeWithText(file.name).assertIsDisplayed().performTouchInput { click() }
        compose.onNodeWithText("完成选择（1）").assertIsDisplayed().performTouchInput { click() }
        compose.runOnIdle {
            assertEquals(listOf(Action.Select(setOf(file.path)), Action.FinishPicking), requests)
        }
    }
}
