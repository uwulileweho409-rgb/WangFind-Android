package com.wangfind.android.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangfind.android.model.Action
import com.wangfind.android.model.Filter
import com.wangfind.android.model.Op
import com.wangfind.android.model.Page
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InboxGroupDeviceTest {
    @get:Rule val compose = createComposeRule()
    private val base = designData(Page.HOME)
    private val first = base.items.first()
    private val files = List(5) { i ->
        val name = "课程讲义-${i + 1}.pdf"
        first.copy(name = name, path = "${base.path}/$name", id = i + 1L)
    }
    private val start = base.copy(items = files + base.items[1], favorites = emptyList())
    private val sent = mutableListOf<Action>()

    @Test fun firstScanPreviewDoesNotAutoPageAndRevealsTheActualFourthFile() {
        val old = files.map { it.copy(baseline = true) }
        val preview = start.copy(items = old, more = true)
        compose.setContent { RenderViewport(Viewport(393, 786)) { WangFindApp(preview) { sent.add(it) } } }
        compose.onNodeWithText(old[2].name).assertIsDisplayed()
        compose.onNodeWithText(old[3].name).assertDoesNotExist()
        compose.onNodeWithText("加载更多").assertDoesNotExist()
        compose.runOnIdle { assertTrue(sent.isEmpty()) }
        if (captureOption("wfCapture") == "true") compose.saveViewport("history-preview")
        compose.onNodeWithText("显示更多历史文件").assertIsDisplayed().performClick()
        compose.onNodeWithText("显示更多历史文件").assertDoesNotExist()
        if (captureOption("wfCapture") == "true") compose.saveViewport("history-all")
        compose.onNodeWithText(old[3].name).performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf(Action.Do(Op.OPEN, listOf(old[3]))), sent.filterIsInstance<Action.Do>()) }
    }

    @Test fun groupRevealsActualRowsAndTheSecondFileRemainsAnIndividualTarget() {
        compose.setContent { RenderViewport(Viewport(393, 786)) { WangFindApp(start) { sent.add(it) } } }
        compose.onNodeWithText(files.first().name).assertIsDisplayed()
        compose.onNodeWithText(files[1].name).assertDoesNotExist()
        compose.onNodeWithText("同期发现 5 项").assertIsDisplayed()
        compose.onNodeWithText(base.items[1].name).assertIsDisplayed()
        if (captureOption("wfCapture") == "true") compose.saveViewport("inbox-group")
        compose.onNodeWithContentDescription("展开同期文件").performClick()
        compose.onNodeWithText(files[1].name).assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf(Action.Do(Op.OPEN, listOf(files[1]))), sent) }
        compose.onNodeWithContentDescription("收起同期文件").performClick()
        compose.onNodeWithText(files[1].name).assertDoesNotExist()
        compose.onNodeWithText(files[0].name).assertIsDisplayed()
    }

    @Test fun filteringOrChoosingNeverOffersAWholeBatchAsASingleFile() {
        var state by mutableStateOf(start)
        compose.setContent { RenderViewport(Viewport(393, 786)) { WangFindApp(state) { sent.add(it) } } }
        compose.onNodeWithText("同期发现 5 项").assertIsDisplayed()
        compose.runOnIdle { state = start.copy(filter = Filter(kind = "文档")) }
        compose.onNodeWithContentDescription("展开同期文件").assertDoesNotExist()
        compose.onNodeWithText(files[1].name).assertExists()
        compose.runOnIdle { state = start.copy(selected = setOf(files[0].path)) }
        compose.onNodeWithContentDescription("展开同期文件").assertDoesNotExist()
        compose.onNodeWithText(files[1].name).performClick()
        compose.runOnIdle {
            assertEquals(Action.Select(setOf(files[0].path, files[1].path)), sent.last())
        }
    }
}
