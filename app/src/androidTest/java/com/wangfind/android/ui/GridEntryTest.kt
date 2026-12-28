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
import com.wangfind.android.model.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GridEntryTest {
    @get:Rule val compose = createComposeRule()

    private fun checkPage(page: Page, size: Viewport) {
        val base = designData(page)
        val file = base.items.first()
        var scene by mutableStateOf(base.copy(query = if (page == Page.SEARCH) "毕业" else "", grid = false,
            theme = ThemeMode.DARK, items = listOf(file)))
        val sent = mutableListOf<Action>()
        compose.setContent {
            RenderViewport(size) {
                WangFindApp(scene) { action ->
                    sent += action
                    if (action == Action.ToggleGrid) scene = scene.copy(grid = !scene.grid)
                }
            }
        }
        compose.onNodeWithContentDescription("显示与选择").assertIsDisplayed().performTouchInput { click() }
        compose.onNodeWithText("切换为网格").performScrollTo().assertIsDisplayed().performTouchInput { click() }
        compose.runOnIdle { assertTrue(scene.grid); assertEquals(listOf(Action.ToggleGrid), sent) }
        val locate = "定位 ${file.name}"
        val menu = "${file.name} 的更多操作"
        compose.onNodeWithTag("wangfind-content").performScrollToNode(hasContentDescription(locate))
        if (page == Page.SEARCH) compose.onNodeWithText("Download").assertIsDisplayed()
        else compose.onNodeWithText("Download").assertDoesNotExist()
        compose.onNodeWithContentDescription(menu).assertIsDisplayed()
        compose.onNodeWithContentDescription(locate).assertIsDisplayed().performTouchInput { click() }
        compose.runOnIdle {
            assertEquals(listOf(Action.ToggleGrid, Action.Do(Op.LOCATE, listOf(file))), sent)
            scene = scene.copy(selected = setOf(file.path))
        }
        compose.onNodeWithContentDescription(locate).assertDoesNotExist()
        compose.onNodeWithContentDescription(menu).assertDoesNotExist()
        compose.onNodeWithText(file.name).assertIsDisplayed().performTouchInput { click() }
        compose.runOnIdle {
            assertEquals(Action.Select(emptySet()), sent.last())
            scene = scene.copy(selected = emptySet(), picking = true)
        }
        compose.onNodeWithContentDescription(locate).assertDoesNotExist()
        compose.onNodeWithContentDescription(menu).assertDoesNotExist()
        compose.onNodeWithText(file.name).assertIsDisplayed().performTouchInput { click() }
        compose.runOnIdle {
            assertEquals(listOf(Action.ToggleGrid, Action.Do(Op.LOCATE, listOf(file)), Action.Select(emptySet()),
                Action.Select(setOf(file.path))), sent)
        }
    }
    @Test fun searchGridThroughDisplaySheet() = checkPage(Page.SEARCH, Viewport(320,640,200))
    @Test fun homeGridThroughDisplaySheet() = checkPage(Page.HOME, Viewport(393,786,150))
}
