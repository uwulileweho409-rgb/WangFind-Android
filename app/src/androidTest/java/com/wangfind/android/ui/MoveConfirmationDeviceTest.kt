package com.wangfind.android.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangfind.android.model.Action
import com.wangfind.android.model.DirectoryTarget
import com.wangfind.android.model.Page
import com.wangfind.android.model.UiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic empty destination. Record requests only, never move a file. */
@RunWith(AndroidJUnit4::class)
class MoveConfirmationDeviceTest {
    @get:Rule val compose = createComposeRule()

    private val ready = UiState(
        page = Page.FILES, granted = true, roots = mapOf("/synthetic" to "手机存储"),
        path = "/synthetic/Download/目标", clipboard = 1, cut = true, clipboardRevision = 17L,
        directoryTarget = DirectoryTarget("/synthetic/Download/目标", "/synthetic", "test", "2:5"),
    )
    private var scene by mutableStateOf(ready)
    private val requests = mutableListOf<Action>()

    private fun launch() {
        compose.setContent { WangFindApp(scene) { requests += it } }
    }

    private fun openMove() {
        compose.onNodeWithText("这个文件夹是空的").assertExists()
        compose.onNodeWithText("粘贴到这里").assertIsDisplayed().performClick()
        compose.onNodeWithText("移动 1 项？").assertIsDisplayed()
        compose.onNodeWithText(ready.path, substring = true).assertIsDisplayed()
        compose.onNodeWithText("移动").assertIsEnabled()
    }

    @Test fun bothImportMenusSendTheDirectoryDisplayedWhenOpened() {
        launch()
        val expected = Action.Import(requireNotNull(ready.directoryTarget))
        for (menu in listOf("新建或导入", "浏览选项")) {
            compose.onNodeWithContentDescription(menu).performClick()
            compose.onNodeWithText("从系统文件选择器导入").performScrollTo().assertIsDisplayed().performClick()
            compose.onNodeWithText("从系统文件选择器导入").assertDoesNotExist()
        }
        compose.runOnIdle { assertEquals(listOf(expected, expected), requests) }
    }

    @Test fun aViewMenuCannotAdoptAReplacementDirectoryForImport() {
        launch()
        compose.onNodeWithContentDescription("浏览选项").performClick()
        compose.onNodeWithText("从系统文件选择器导入").assertExists()
        compose.runOnIdle { scene = ready.copy(directoryTarget = ready.directoryTarget?.copy(identity = "2:8")) }
        compose.onNodeWithText("从系统文件选择器导入").assertDoesNotExist()
        compose.onNodeWithText("导入目标已变化，请重新打开浏览选项").assertExists()
        compose.runOnIdle { assertTrue(requests.isEmpty()) }
    }

    @Test fun anUnboundDirectoryCanBeBrowsedButCannotReceiveFiles() {
        scene = ready.copy(directoryTarget = null)
        launch()
        compose.onNodeWithText("这个文件夹是空的").assertIsDisplayed()
        compose.onNodeWithText("无法确认目标文件夹，请刷新或重新选择。").assertIsDisplayed()
        compose.onNodeWithText("粘贴到这里").assertDoesNotExist()
        compose.onNodeWithContentDescription("新建或导入").performClick()
        compose.onNodeWithText("无法确认目标文件夹，请重新选择").assertIsDisplayed()
        compose.onNodeWithText("新建文件夹").assertDoesNotExist()
        compose.onNodeWithText("新建文件").assertDoesNotExist()
        compose.onNodeWithText("从系统文件选择器导入").assertDoesNotExist()
        compose.runOnIdle { assertTrue(requests.isEmpty()) }
    }

    @Test fun sameEmptyFolderRefreshPreservesNameAndBlocksCreationUntilReady() {
        launch()
        compose.onNodeWithContentDescription("新建或导入").performClick()
        val create = compose.onNodeWithText("新建文件").assertIsDisplayed()
        if (android.os.Build.VERSION.SDK_INT >= 29 && System.getProperty("wfHostScreens") != null) {
            val clock = compose.mainClock
            clock.autoAdvance = false
            try {
                create.performClick()
                clock.advanceTimeBy(320L)
                compose.editFocusedHostDialog("", "current.txt") { scene = ready.copy(loading = it) }
                clock.advanceTimeBy(320L)
            } finally {
                clock.autoAdvance = true
            }
        } else {
            create.performClick()
            compose.onNode(hasSetTextAction()).performTextInput("current.txt")
            compose.onNodeWithText("确定").assertIsEnabled()
            compose.runOnIdle { scene = ready.copy(loading = true) }
            compose.onNodeWithText("确定").assertIsNotEnabled()
            compose.onNodeWithText("current.txt").assertExists()
            compose.runOnIdle { scene = ready }
            compose.onNodeWithText("确定").assertIsEnabled().performClick()
        }
        compose.runOnIdle { assertEquals(listOf(Action.Create("current.txt", false, ready.directoryTarget)), requests) }
    }

    @Test fun sameEmptyFolderRefreshPreservesConsentAndBlocksMoveUntilReady() {
        launch()
        openMove()
        compose.runOnIdle { scene = ready.copy(loading = true) }
        compose.onNodeWithText("移动 1 项？").assertIsDisplayed()
        compose.onNodeWithText(ready.path, substring = true).assertIsDisplayed()
        compose.onNodeWithText("移动").assertIsNotEnabled().performTouchInput { click() }
        compose.runOnIdle {
            assertTrue(requests.isEmpty())
            scene = ready
        }
        compose.onNodeWithText("移动 1 项？").assertIsDisplayed()
        compose.onNodeWithText(ready.path, substring = true).assertIsDisplayed()
        compose.onNodeWithText("移动").assertIsEnabled().performClick()
        compose.onNodeWithText("移动 1 项？").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf(Action.Paste(ready)), requests) }
    }

    private fun checkInvalidation(invalid: UiState) {
        openMove()
        compose.runOnIdle { scene = invalid }
        compose.onNodeWithText("移动 1 项？").assertDoesNotExist()
        compose.onNodeWithText("移动").assertDoesNotExist()
        compose.runOnIdle { scene = ready }
        compose.onNodeWithText("移动 1 项？").assertDoesNotExist()
        compose.runOnIdle { assertTrue(requests.isEmpty()) }
    }

    @Test fun errorChangedPathOrLossOfAccessRetiresConfirmationEvenAfterRecovery() {
        launch()
        checkInvalidation(ready.copy(error = "目录不可访问"))
        checkInvalidation(ready.copy(path = "/synthetic/Download/其他"))
        checkInvalidation(ready.copy(directoryTarget = ready.directoryTarget?.copy(identity = "2:7")))
        checkInvalidation(ready.copy(directoryTarget = null))
        checkInvalidation(ready.copy(granted = false))
        checkInvalidation(ready.copy(roots = emptyMap()))
    }

    @Test fun changedClipboardRetiresConfirmationEvenAfterRecovery() {
        launch()
        checkInvalidation(ready.copy(clipboardRevision = 18L))
        checkInvalidation(ready.copy(clipboard = 2))
        checkInvalidation(ready.copy(cut = false))
    }

    @Test fun oldMoveConfirmationCannotSubmitOrDismissTheNextSameSizeMove() {
        launch()
        openMove()
        val oldConfirm = checkNotNull(compose.onNodeWithText("移动")
            .fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        val next = ready.copy(clipboardRevision = 18L)
        compose.runOnIdle { scene = next }
        compose.onNodeWithText("移动 1 项？").assertDoesNotExist()
        openMove()
        compose.runOnIdle {
            oldConfirm()
            assertTrue(requests.isEmpty())
        }
        compose.onNodeWithText("移动").performClick()
        compose.runOnIdle { assertEquals(listOf(Action.Paste(next)), requests) }
    }

    @Test fun aCopyAndACancelBelongToTheDisplayedRevisionEvenWhenLabelsDoNotChange() {
        val first = ready.copy(cut = false)
        scene = first
        launch()
        val paste = compose.onNodeWithText("粘贴到这里")
        val cancel = compose.onNodeWithContentDescription("取消待处理操作")
        val stalePaste = checkNotNull(paste.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        val staleCancel = checkNotNull(cancel.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        val next = first.copy(clipboardRevision = 18L)
        compose.runOnIdle { scene = next }
        compose.runOnIdle {
            stalePaste()
            staleCancel()
            // A disposed button may ignore the callback, but it must never send the new revision.
            assertTrue(requests.all { it == Action.Paste(first) || it == Action.ClearClipboard(first.clipboardRevision) })
            requests.clear()
        }
        paste.performClick()
        cancel.performClick()
        compose.runOnIdle {
            assertEquals(listOf(Action.Paste(next), Action.ClearClipboard(next.clipboardRevision)), requests)
        }
    }
}
