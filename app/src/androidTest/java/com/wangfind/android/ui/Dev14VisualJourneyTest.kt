package com.wangfind.android.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangfind.android.matchesCommittedRemoval
import com.wangfind.android.model.Action
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Op
import com.wangfind.android.model.Page
import com.wangfind.android.model.ThemeMode
import com.wangfind.android.ops.TrashEntry
import com.wangfind.android.storage.Browser
import com.wangfind.android.withRows
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic UI deliveries only. No request goes to the filesystem or operation queue. */
@RunWith(AndroidJUnit4::class)
class Dev14VisualJourneyTest {
    @get:Rule val compose = createComposeRule()
    private val base = designData(Page.SEARCH).copy(favorites = emptyList())
    private var scene by mutableStateOf(base)
    private val commands = mutableListOf<Action.Do>()
    private val video = base.items.first { it.ext == "mp4" }.copy(
        name = "WFVideo-a03.mp4", path = "/synthetic/Download/WFVideo-a03.mp4",
        id = 101L, identity = "7:101", source = "com.android.shell", size = 101L shl 20,
    )

    private fun mount() {
        compose.setContent {
            RenderViewport(Viewport(320, 640, 200)) {
                WangFindApp(scene) { action ->
                    when (action) {
                        is Action.Do -> commands += action
                        is Action.Select -> scene = scene.copy(selected = action.paths)
                        else -> Unit
                    }
                }
            }
        }
    }

    // saveViewport draws the activity. Do not mislabel a background as a dialog screenshot.
    private fun frame(label: String) {
        if (captureOption("wfCapture") == "true") compose.saveViewport("dev14-$label-w320-f200")
    }

    private fun tap(label: String) {
        compose.onNodeWithText(label).assertIsDisplayed().assertIsEnabled().performClick()
    }

    private fun refresh() {
        compose.runOnIdle {
            scene = scene.withRows(scene.items.map { it.copy() }, keepOutside = true)
                .copy(listingGeneration = scene.listingGeneration + 1)
        }
        compose.onNodeWithText("文件状态已变化").assertDoesNotExist()
    }

    private fun confirmOne(target: Entry, op: Op) {
        val purge = op == Op.PURGE
        val title = if (purge) "永久删除 1 项？" else "将 1 项移入回收站？"
        val action = if (purge) "永久删除" else "移入回收站"
        val path = if (purge) target.evidence else target.path
        compose.onNodeWithContentDescription("${target.name} 的更多操作").assertIsDisplayed().performClick()
        refresh()
        if (purge) compose.onNodeWithText("还原").assertIsDisplayed()
        tap(if (purge) "永久删除" else "删除")
        compose.onNodeWithText(title).assertIsDisplayed()
        refresh()
        compose.onNodeWithText(if (purge) "无法恢复" else "可在望寻的回收站还原", substring = true)
            .assertIsDisplayed()
        compose.onNode(hasScrollToIndexAction() and hasAnyAncestor(isDialog())).performScrollToNode(hasText(path))
        compose.onNodeWithText(path).assertIsDisplayed()
        compose.onNodeWithText("取消").assertIsDisplayed().assertIsEnabled()
        compose.runOnIdle { assertTrue(commands.isEmpty()) }
        tap(action)
        compose.onNodeWithText(title).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(listOf(Action.Do(op, listOf(target))), commands)
            // The UI keeps the row until the synthetic commit arrives, even after confirmation.
            assertTrue(target in scene.items)
            val remaining = scene.items.filterNot { it.matchesCommittedRemoval(target, purge) }
            scene = scene.withRows(remaining, keepOutside = true, removed = target)
        }
        compose.onNodeWithText(target.name).assertDoesNotExist()
    }

    @Test fun sizeSearchSubmissionShowsAnActualZeroResultStateAfterCommit() {
        scene = base.copy(query = "size:>100MB", items = emptyList(), loading = true)
        mount()
        compose.mainClock.advanceTimeBy(SEARCH_FEEDBACK_MS + 80L)
        compose.onNodeWithText("正在搜索").assertIsDisplayed()
        compose.onNodeWithText("共 0 项").assertDoesNotExist()
        frame("search-loading")
        compose.runOnIdle { scene = scene.copy(loading = false, items = listOf(video)) }
        compose.onNodeWithText("共 1 项").assertIsDisplayed()
        compose.onNodeWithText("101 MB", substring = true).assertIsDisplayed()
        compose.onNodeWithContentDescription("定位 ${video.name}").assertIsDisplayed()
        frame("search-101mb")
        confirmOne(video, Op.TRASH)
        compose.onNodeWithText("共 0 项").assertIsDisplayed()
        compose.onNodeWithText("没有找到文件").assertIsDisplayed()
        compose.onNodeWithText("正在搜索").assertDoesNotExist()
        frame("search-zero-after-trash")
    }

    @Test fun activeSizeFilterKeepsTheWholeThresholdAndUnitAtDoubleFont() {
        scene = base.copy(query = "size:>100MB", items = listOf(video))
        mount()
        // A text matcher alone also finds labels that Android draws as “大于 10…”.
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("大于 100 MB", useUnmergedTree = true).assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { read -> assertTrue(read(layouts)) }
        val layout = layouts.single()
        assertFalse("大于 100 MB must not be clipped or ellipsized at 320dp / 200%",
            layout.hasVisualOverflow || (0 until layout.lineCount).any(layout::isLineEllipsized))
    }

    @Test fun darkSearchSelectionRetainsBothLongNamesAndCancelSendsNothing() {
        val stem = "毕业设计研究资料汇编（含用户研究、竞品对比、功能实现、迭代与最终答辩材料）"
        val rows = listOf("Download" to "pdf", "Documents" to "docx").mapIndexed { index, (folder, ext) ->
            val name = "${stem}Revision_019.$ext"
            base.items.first { it.ext == ext }.copy(
                name = name, path = "/synthetic/$folder/$name", identity = "7:${200 + index}", id = 201L + index,
            )
        }
        scene = base.copy(theme = ThemeMode.DARK, items = rows, query = "毕业设计")
        mount()
        compose.onNodeWithText(rows.first().name).assertIsDisplayed().performTouchInput { longClick() }
        tap("全选")
        refresh()
        compose.onNodeWithText("已选 2 项").assertIsDisplayed()
        for (row in rows) {
            compose.onNodeWithTag("wangfind-content").performScrollToNode(hasText(row.name))
            compose.onNodeWithText(row.name).assertIsDisplayed().assertIsSelected()
        }
        for (label in listOf("复制", "剪切", "分享", "删除", "更多")) {
            compose.onNodeWithText(label).assertIsDisplayed().assertIsEnabled().assertHasClickAction()
        }
        frame("search-selected-dark")
        tap("删除")
        compose.onNodeWithText("将 2 项移入回收站？").assertIsDisplayed()
        compose.onNodeWithText("移入回收站").assertIsDisplayed().assertIsEnabled()
        tap("取消")
        compose.onNodeWithText("已选 2 项").assertIsDisplayed()
        compose.runOnIdle { assertTrue(commands.isEmpty()) }
    }

    @Test fun darkTrashPurgeRetainsAnotherReceipt() {
        fun receipt(id: String, source: String, size: Long, time: Long) = Browser.trash(TrashEntry(
            id = id, original = File(source), trashedAt = time, directory = false, size = size,
            receiptPairIntact = true, payloadBinding = "synthetic-$id",
        ))
        val target = receipt("b52a9897-dc1e-4667-b723-994b6d8799be", video.path, video.size, video.seen)
        val other = receipt("dbdd40d7-062c-40ad-a072-1dee2307de84", "/synthetic/Documents/oldreceipt.txt",
            31L, video.seen - 60_000L)
        scene = base.copy(page = Page.TRASH, theme = ThemeMode.DARK, items = listOf(target, other))
        mount()
        compose.onNodeWithText("2 项").assertIsDisplayed()
        compose.onNodeWithText("101 MB", substring = true).assertIsDisplayed()
        frame("trash-dark")
        confirmOne(target, Op.PURGE)
        compose.onNodeWithText("1 项").assertIsDisplayed()
        compose.onNodeWithText(other.name).assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf(other), scene.items) }
        frame("trash-after-purge-dark")
    }
}
