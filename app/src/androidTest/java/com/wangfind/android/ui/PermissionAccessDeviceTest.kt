package com.wangfind.android.ui

import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangfind.android.model.Action
import com.wangfind.android.model.Page
import com.wangfind.android.model.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PermissionAccessDeviceTest {
    @get:Rule val compose = createComposeRule()

    private fun copy(piece: String) {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(piece, substring = true, useUnmergedTree = true).assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { read -> assertTrue(read(layouts)) }
        val result = layouts.single()
        val text = result.layoutInput.text.text
        assertFalse(text, (0 until result.lineCount).any { result.isLineEllipsized(it) })
        val last = result.lineCount - 1
        val tail = text.substring(result.getLineStart(last), result.getLineEnd(last, visibleEnd = true))
        assertTrue("Short final line in $text", tail.count { it.isLetterOrDigit() } >= 3)
    }

    @Test fun permissionCopyAndBothChoicesFitBeforeScrolling() {
        val home = designData(Page.HOME).copy(granted = false)
        val requests = mutableListOf<Action>()
        var screen by mutableStateOf(Viewport(360, 642))
        var picker by mutableStateOf(false)
        compose.setContent {
            key(screen, picker) {
                RenderViewport(screen) {
                    WangFindApp(home.copy(picking = picker, theme = if (picker) ThemeMode.DARK else ThemeMode.LIGHT)) {
                        requests += it
                    }
                }
            }
        }
        for (size in listOf(Viewport(360, 642), Viewport(320, 640, 200), Viewport(640, 320, 200))) {
            for (selecting in listOf(false, true)) {
                compose.runOnIdle { screen = size; picker = selecting }
                if (size.fontPercent == 100) copy(if (selecting) "为其他应用选择文件" else "按名称、拼音")
                copy(if (Build.VERSION.SDK_INT >= 30) "管理所有文件" else "访问共享存储")
                copy("仅存本机")
                compose.onNodeWithText(home.items.first().name).assertDoesNotExist()
                val view = compose.onNodeWithTag("wf-controlled-viewport").fetchSemanticsNode().boundsInRoot
                val grant = compose.onNodeWithText("授权访问文件").assertHasClickAction()
                val decline = compose.onNodeWithText("暂不授权").assertHasClickAction()
                val areas = listOf(grant, decline).map { it.fetchSemanticsNode().touchBoundsInRoot.intersect(view) }
                val minimum = 48f * view.width / size.width
                assertTrue("$size $areas", areas.all { minOf(it.width, it.height) + 1f >= minimum })
                if (size.width > size.height) assertTrue(areas[1].right <= areas[0].left + 1f)
                else assertTrue(areas[0].bottom <= areas[1].top + 1f)
                if (captureOption("wfCapture") == "true" && !selecting) {
                    compose.saveViewport("permission-choice-${size.width}-f${size.fontPercent}")
                }
                decline.performTouchInput { click() }
                grant.performTouchInput { click() }
                compose.runOnIdle {
                    assertEquals(listOf(Action.Back, Action.Grant), requests)
                    requests.clear()
                }
            }
        }
    }

    @Test fun shortSplitWindowScrollsToBothActionsAfterAnError() {
        val error = "授权中断。请回到系统设置检查文件访问权限。".repeat(3)
        val state = designData(Page.HOME).copy(granted = false, error = error)
        compose.setContent { RenderViewport(Viewport(320, 300, 200)) { WangFindApp(state) {} } }
        compose.onNodeWithText(error).performScrollTo().assertIsDisplayed()
        for (name in listOf("授权访问文件", "暂不授权")) {
            compose.onNodeWithText(name).performScrollTo().assertIsDisplayed().assertIsEnabled().assertHasClickAction()
        }
    }
}
