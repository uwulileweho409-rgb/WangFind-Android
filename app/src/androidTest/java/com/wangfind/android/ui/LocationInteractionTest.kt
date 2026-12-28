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
class LocationInteractionTest {
    @get:Rule val compose = createComposeRule()
    private val sent = mutableListOf<Action>()

    @Test fun volumeLabelsKeepSameNamedFilesAndTheirActionsDistinctInListAndGrid() {
        var scene by mutableStateOf(sameNamedDocuments())
        val item = scene.items.last()
        val name = item.name
        val first = "内部存储 / Download"
        val second = "存储卡 / Download"
        compose.setContent {
            RenderViewport(Viewport(393, 786)) { WangFindApp(scene) { sent += it } }
        }
        compose.onAllNodesWithText(name).assertCountEquals(2)
        compose.onNodeWithText(first).assertIsDisplayed()
        compose.onNodeWithText(second).assertIsDisplayed()
        compose.onNodeWithContentDescription("定位 $name，$second").assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(listOf(Action.Do(Op.LOCATE, listOf(item))), sent)
            scene = scene.copy(grid = true)
        }
        compose.onNodeWithText(first).assertIsDisplayed()
        compose.onNodeWithText(second).assertIsDisplayed()
        compose.onNodeWithContentDescription("$name，$second 的更多操作").assertIsDisplayed()
        compose.onNodeWithText(second).performClick()
        compose.runOnIdle { assertEquals(Action.Do(Op.OPEN, listOf(item)), sent.last()) }
    }

    @Test fun tappingTheSelectedVolumeFolderUsesItsFullPath() {
        val relative = "/资料/实验报告/附件"
        val scene = sameNamedDocuments().copy(
            page = Page.STORAGE, usage = designUsage().copy(
                folders = listOf("/synthetic$relative" to (8L shl 30), "/sd-card$relative" to (4L shl 30)),
            ),
        )
        compose.setContent {
            RenderViewport(Viewport(360, 720)) { WangFindApp(scene) { sent += it } }
        }
        compose.onNodeWithText("内部存储 · 附件").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("存储卡 · 附件").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf(Action.Browse("/sd-card$relative")), sent) }
    }

    @Test fun narrowLargeTypeShowsTheCurrentFolderAndEveryAncestorIsReachable() {
        val ancestor = "/synthetic/Download/毕业设计"
        val path = "$ancestor/提交材料/附件"
        val scene = designData(Page.FILES).copy(path = path, tabs = listOf(path), items = emptyList())
        var viewport by mutableStateOf(Viewport(320, 640, 200))
        compose.setContent {
            RenderViewport(viewport) { WangFindApp(scene) { sent += it } }
        }
        for (size in listOf(Viewport(640, 320, 200), Viewport(320, 640, 200))) {
            compose.runOnIdle { viewport = size }
            val action = compose.onNodeWithContentDescription("展开完整路径").assertIsDisplayed()
            val current = compose.onNodeWithText("附件").assertIsDisplayed().assertHasClickAction()
            val frame = compose.onNodeWithTag("wf-controlled-viewport").fetchSemanticsNode().boundsInRoot
            val touch = action.fetchSemanticsNode().touchBoundsInRoot
            assertTrue(touch.width + 1 >= 48 * frame.width / size.width)
            assertTrue(touch.right <= current.fetchSemanticsNode().touchBoundsInRoot.left + 1)
            compose.onNodeWithContentDescription("新建或导入").assertIsDisplayed()
            compose.onNodeWithText("内部存储").assertDoesNotExist()
        }
        compose.onNodeWithContentDescription("展开完整路径").performClick()
        compose.onNodeWithText("完整路径").assertIsDisplayed()
        compose.onNodeWithText(path).assertIsDisplayed()
        compose.onNodeWithText("内部存储").assertIsDisplayed().assertHasClickAction()
        compose.onNodeWithText("毕业设计").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf(Action.Browse(ancestor)), sent) }
    }

    @Test fun aReadyFileRejectedByTheCallerIsDistinctFromAnUnfinishedDownload() {
        val scene = pickerRestrictions()
        compose.setContent {
            RenderViewport(Viewport(360, 720, 150)) { WangFindApp(scene) { sent += it } }
        }
        val mismatch = compose.onNodeWithText("类型不符", substring = true)
        mismatch.assertIsDisplayed().assertIsNotEnabled()
        val pending = compose.onNodeWithText("待确认", substring = true)
        compose.onNodeWithText("文件尚未写入完成").assertDoesNotExist()
        pending.assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithText(scene.items[1].name).assertIsNotEnabled()
        compose.onNodeWithText(scene.items[2].name).assertIsNotEnabled()
        compose.onNodeWithText(scene.items[0].name).assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf(Action.Select(setOf(scene.items[0].path))), sent) }
    }
}
