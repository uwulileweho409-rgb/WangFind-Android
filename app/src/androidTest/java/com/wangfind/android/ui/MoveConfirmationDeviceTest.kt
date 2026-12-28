package com.wangfind.android.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangfind.android.model.Action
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
        path = "/synthetic/Download/目标", clipboard = 1, cut = true,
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
        compose.runOnIdle { assertEquals(listOf(Action.Paste), requests) }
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
        checkInvalidation(ready.copy(granted = false))
        checkInvalidation(ready.copy(roots = emptyMap()))
    }

    @Test fun changedClipboardRetiresConfirmationEvenAfterRecovery() {
        launch()
        checkInvalidation(ready.copy(clipboard = 2))
        checkInvalidation(ready.copy(cut = false))
    }
}
