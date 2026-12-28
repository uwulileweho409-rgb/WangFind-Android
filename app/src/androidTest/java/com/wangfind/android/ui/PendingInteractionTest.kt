package com.wangfind.android.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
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
class PendingInteractionTest {
    @get:Rule val compose = createComposeRule()

    private val base = designData(Page.HOME)
    private val item = base.items.first().copy(pending = true)
    private val pending = base.copy(page = Page.SEARCH, query = "is:pending ext:pdf", items = listOf(item))
    private val sent = mutableListOf<Action>()

    private fun noFileActions() {
        for (label in listOf(
            "复制", "复制路径", "剪切", "分享", "预览", "使用其他应用打开", "重命名", "选择范围",
            "多选", "全选", "删除", "永久删除", "压缩为 ZIP", "添加到收藏夹", "解压到新文件夹",
        )) compose.onNodeWithText(label).assertDoesNotExist()
    }

    @Test fun pendingAttributesCannotCopyAnythingAndLocationUsesTheCurrentRow() {
        var scene by mutableStateOf(pending)
        compose.setContent { WangFindApp(scene) { sent += it } }
        compose.onNodeWithText(PENDING_NOTICE).assertIsDisplayed()
        val row = compose.onNodeWithText(item.name).assertIsDisplayed()
        val semantics = row.fetchSemanticsNode().config
        assertNull(semantics.getOrNull(SemanticsActions.OnLongClick))
        assertEquals("查看待确认文件属性", semantics.getOrNull(SemanticsActions.OnClick)?.label)
        row.performClick()
        compose.onNodeWithText("属性").assertIsDisplayed()
        val path = compose.onNodeWithText(item.path).performScrollTo().assertIsDisplayed().fetchSemanticsNode()
        assertNull(path.config.getOrNull(SemanticsActions.CopyText))
        noFileActions()
        val refreshed = item.copy(confirmed = item.confirmed + 1000)
        compose.runOnIdle { scene = scene.copy(items = listOf(refreshed)) }
        compose.onNodeWithText("打开所在文件夹").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf(Action.Do(Op.LOCATE, listOf(refreshed))), sent) }
    }

    @Test fun chineseStatusQueryAndOverflowMenusNeverOfferBulkOrFileActions() {
        val rows = List(75) { n ->
            if (n == 0) item else item.copy(name = "附件$n.pdf", path = "${base.path}/附件$n.pdf")
        }
        val scene = pending.copy(query = "状态：待确认", items = rows, more = true)
        compose.setContent { WangFindApp(scene) { sent += it } }
        compose.onNodeWithText(PENDING_NOTICE).assertIsDisplayed()
        compose.onNodeWithContentDescription("显示选项").performClick()
        compose.onNodeWithText("切换为网格").assertIsDisplayed()
        compose.onNodeWithText("显示隐藏文件").assertDoesNotExist()
        noFileActions()
        compose.onNodeWithText("刷新").performScrollTo().performClick()
        compose.onNodeWithContentDescription("${item.name} 的更多操作").assertIsDisplayed().performClick()
        compose.onNodeWithText("属性").assertIsDisplayed()
        noFileActions()
        compose.onNodeWithText("打开所在文件夹").assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(listOf(Action.Refresh, Action.Do(Op.LOCATE, listOf(item))), sent)
        }
    }

    @Test fun aPendingTransitionCancelsAnExistingDeleteConfirmation() {
        val ready = item.copy(pending = false)
        var scene by mutableStateOf(base.copy(
            page = Page.FILES, items = listOf(ready), selected = setOf(ready.path),
        ))
        compose.setContent { WangFindApp(scene) { sent += it } }
        compose.onNodeWithText("删除").performClick()
        compose.onNodeWithText("移入回收站").assertIsDisplayed()
        compose.runOnIdle { scene = scene.copy(items = listOf(item), selected = emptySet()) }
        compose.onNodeWithText("移入回收站").assertDoesNotExist()
        compose.onNodeWithText("文件状态已变化").assertIsDisplayed()
        compose.onNodeWithText("返回列表").performClick()
        compose.runOnIdle { assertTrue(sent.isEmpty()) }
    }

    @Test fun explicitlyWaitingAndLiteralSearchHaveDifferentEmptyStates() {
        var scene by mutableStateOf(pending.copy(items = emptyList()))
        compose.setContent { WangFindApp(scene) { sent += it } }
        compose.onNodeWithText("没有匹配的待确认文件").assertIsDisplayed()
        compose.onNodeWithText("重新检查").performClick()
        compose.runOnIdle { scene = scene.copy(query = "name:is:pending") }
        compose.onNodeWithText("没有匹配的待确认文件").assertDoesNotExist()
        compose.onNodeWithText("没有找到文件").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf(Action.Refresh), sent) }
    }
}
