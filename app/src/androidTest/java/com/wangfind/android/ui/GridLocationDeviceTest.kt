package com.wangfind.android.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangfind.android.model.Action
import com.wangfind.android.model.Op
import com.wangfind.android.model.Page
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GridLocationDeviceTest {
    @get:Rule val compose = createComposeRule()

    @Test fun distinctSearchGridNamesShowParentsAndExposeSeparateLocateAndMenuTargets() {
        val source = designData(Page.SEARCH)
        val file = source.items.first()
        val scene = source.copy(query = "毕业", grid = true, items = listOf(file))
        var screen by mutableStateOf(Viewport(393, 786, 150))
        val requests = mutableListOf<Action>()
        compose.setContent { RenderViewport(screen) { WangFindApp(scene) { requests.add(it) } } }
        for (size in listOf(screen, Viewport(320, 640, 200), Viewport(320, 640))) {
            compose.runOnIdle { screen = size; requests.clear() }
            val name = compose.onNodeWithText(file.name).assertIsDisplayed()
            if (captureOption("wfCapture") == "true") compose.saveViewport("grid-unique-f${size.fontPercent}")
            compose.onNodeWithText("Download").assertIsDisplayed()
            val locate = compose.onNodeWithContentDescription("定位 ${file.name}").assertIsDisplayed()
            val menu = compose.onNodeWithContentDescription("${file.name} 的更多操作").assertIsDisplayed()
            val first = locate.assertHasClickAction().fetchSemanticsNode().touchBoundsInRoot
            val second = menu.assertHasClickAction().fetchSemanticsNode().touchBoundsInRoot
            val width = compose.onNodeWithTag("wf-controlled-viewport").fetchSemanticsNode().boundsInRoot.width
            assertTrue(minOf(first.width, first.height, second.width, second.height) + 1f >= 48f * width / size.width)
            assertTrue(first.right <= second.left + 1f || first.bottom <= second.top + 1f)
            locate.performTouchInput { click() }
            name.performTouchInput { click() }
            compose.runOnIdle {
                assertEquals(listOf(Action.Do(Op.LOCATE, listOf(file)), Action.Do(Op.OPEN, listOf(file))), requests)
            }
        }
    }
}
