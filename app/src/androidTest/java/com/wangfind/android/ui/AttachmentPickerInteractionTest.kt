package com.wangfind.android.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangfind.android.model.Action
import com.wangfind.android.model.MAX_ATTACHMENTS
import com.wangfind.android.model.Page
import com.wangfind.android.model.Progress
import com.wangfind.android.model.ThemeMode
import com.wangfind.android.model.UiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic presentation and actions only. This fixture never grants URIs to another package. */
@RunWith(AndroidJUnit4::class)
class AttachmentPickerInteractionTest {
    @get:Rule val compose = createComposeRule()

    private val sent = mutableListOf<Action>()
    private val files = designData(Page.FILES).copy(picking = true, pickerTypes = listOf("application/pdf"))
    private val pdfs = files.items.filter { it.mime == "application/pdf" }.take(2)
    private var state by mutableStateOf(files)

    private fun launch(initial: UiState, size: Viewport = Viewport(393, 786)) {
        state = initial
        compose.setContent {
            RenderViewport(size) {
                WangFindApp(state) { action ->
                    sent += action
                    when (action) {
                        is Action.Select -> state = state.copy(selected = action.paths)
                        Action.FinishPicking -> state = state.copy(pickerBusy = true)
                        else -> Unit
                    }
                }
            }
        }
    }

    private fun capture(label: String) {
        if (captureOption("wfCapture") == "true") compose.saveViewport("attachment-$label")
    }

    @Test fun singleSelectionCanBeReplacedButOnlyConfirmationReturnsIt() {
        launch(files.copy(items = pdfs, scan = Progress("后台核对"), job = Progress("其他任务"), retryTicketId = 9))
        compose.onNodeWithText("单选 · 只读 · PDF").assertIsDisplayed()
        compose.onNodeWithContentDescription("全局搜索").assertIsDisplayed().assertHasClickAction()
        for (unused in listOf("存储", "后台核对", "其他任务", "重试上次操作", "删除", "分享")) {
            compose.onNodeWithText(unused).assertDoesNotExist()
        }
        compose.onNodeWithTag("attachment-confirm").assertDoesNotExist()
        capture("single")
        pdfs.forEach { compose.onNodeWithText(it.name).performClick() }
        compose.onNodeWithText("全选").assertDoesNotExist()
        compose.onNodeWithText("完成选择（1）").assertIsEnabled()
        compose.runOnIdle {
            assertEquals(pdfs.map { Action.Select(setOf(it.path)) }, sent)
            assertEquals(setOf(pdfs.last().path), state.selected)
        }
        compose.onNodeWithTag("attachment-confirm").performTouchInput { click() }
        compose.onNodeWithText("正在准备文件…").assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithTag("attachment-confirm").performTouchInput { click() }
        compose.onNodeWithTag("attachment-cancel").assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(listOf(Action.FinishPicking, Action.CancelPicking), sent.drop(2))
        }
    }

    @Test fun searchAllowsTwoSameNamesFromDifferentVolumesOnlyAfterExplicitConfirmation() {
        val scene = sameNamedDocuments().copy(
            page = Page.SEARCH, query = "毕业设计", picking = true, canPickMany = true,
            pickerTypes = listOf("application/pdf"), theme = ThemeMode.DARK,
        )
        launch(scene)
        compose.onNodeWithContentDescription("筛选条件").assertIsDisplayed().assertHasClickAction()
        compose.onNodeWithText("可多选 · 只读 · PDF").assertIsDisplayed()
        val files = compose.onAllNodesWithText(scene.items.first().name).assertCountEquals(2)
        files[0].performClick()
        files[1].performClick()
        val paths = scene.items.map { it.path }.toSet()
        compose.runOnIdle {
            assertEquals(2, paths.size)
            assertEquals(listOf(Action.Select(setOf(scene.items.first().path)), Action.Select(paths)), sent)
        }
        capture("search-two")
        compose.onNodeWithText("完成选择（2）").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(Action.FinishPicking, sent.single { it !is Action.Select }) }
    }

    @Test fun incompatiblePendingAndDirectoryRowsAreNeverReturnedBySelectAll() {
        val folder = files.items.first { it.dir }
        val mismatch = files.items.first { it.ext == "zip" }.copy(incompatible = true, pending = false)
        val pending = pdfs[1].copy(pending = true)
        val scene = files.copy(canPickMany = true, items = listOf(mismatch, pending, pdfs[0], folder))
        launch(scene)
        compose.onNodeWithText("类型不符", substring = true).assertIsNotEnabled()
        compose.onNodeWithText("待确认", substring = true).assertIsNotEnabled()
        compose.onNodeWithText(pdfs.first().name).performClick()
        compose.onNodeWithText("全选").performClick()
        compose.runOnIdle {
            assertEquals(List(2) { Action.Select(setOf(pdfs.first().path)) }, sent)
            state = state.copy(items = listOf(pdfs.first().copy(incompatible = true)))
        }
        compose.onNodeWithTag("attachment-confirm").assertIsNotEnabled()
        compose.onNodeWithTag("attachment-cancel").performClick()
        compose.runOnIdle { assertEquals(Action.CancelPicking, sent.last()) }
    }

    @Test fun enteringAnotherDirectoryNeverSilentlyClearsCheckedFiles() {
        val folder = files.items.first { it.dir }
        val item = pdfs.first()
        launch(files.copy(items = listOf(folder, item), selected = setOf(item.path), canPickMany = true))
        compose.onNodeWithText(folder.name).performClick()
        compose.onNodeWithText("切换文件夹？").assertIsDisplayed()
        compose.onNode(hasText("取消") and hasAnyAncestor(isDialog())).performClick()
        compose.runOnIdle {
            assertTrue(sent.isEmpty())
            assertEquals(setOf(item.path), state.selected)
        }
        compose.onNodeWithText(folder.name).performClick()
        compose.onNodeWithText("切换文件夹").performClick()
        compose.runOnIdle { assertEquals(listOf(Action.Browse(folder.path)), sent) }
    }

    @Test fun cancellingBeforeSelectionDoesNotReturnAnyFiles() {
        launch(files.copy(items = pdfs, pickerTypes = listOf("*/*")), Viewport(320, 640, 200))
        compose.onNodeWithText("单选 · 只读 · 不限类型").assertIsDisplayed()
        compose.onNodeWithTag("attachment-cancel").assertIsDisplayed().performTouchInput { click() }
        compose.runOnIdle { assertEquals(listOf(Action.CancelPicking), sent) }
    }

    @Test fun limitLeavesCheckedAttachmentsAndTheCancelButtonAvailableAtDoubleFontSize() {
        val files = (0..MAX_ATTACHMENTS).map { n ->
            pdfs.first().copy(name = "样本$n.pdf", path = "/synthetic/Download/样本$n.pdf")
        }
        val selected = files.drop(1).map { it.path }.toSet()
        launch(this.files.copy(items = files, selected = selected, canPickMany = true), Viewport(320, 640, 200))
        compose.onNodeWithText("已选 $MAX_ATTACHMENTS/$MAX_ATTACHMENTS 项").assertIsDisplayed()
        compose.onNodeWithText("完成选择（$MAX_ATTACHMENTS）").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithTag("attachment-cancel").assertIsDisplayed()
        capture("limit")
        compose.onNodeWithText(files.first().name).performClick()
        compose.onNodeWithText("一次最多选择 $MAX_ATTACHMENTS 项", substring = true).assertIsDisplayed()
        compose.onNodeWithText("知道了").performClick()
        compose.runOnIdle {
            assertTrue(sent.isEmpty())
            assertEquals(selected, state.selected)
        }
    }
}
