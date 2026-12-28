package com.wangfind.android.archive

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangfind.android.model.ThemeMode
import com.wangfind.android.ops.ArchiveItem
import com.wangfind.android.ui.WangFindTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise the actual read-only screen with synthetic in-memory metadata. */
@RunWith(AndroidJUnit4::class)
class ArchiveDeviceTest {
    @get:Rule val screen = createComposeRule()

    private fun fixture(entries: List<ArchiveItem>, theme: ThemeMode) {
        val snapshot = ArchiveLoad.Ready(ArchiveCatalog.build(entries), 500)
        screen.setContent {
            WangFindTheme(theme) {
                ArchiveBrowser(snapshot, "合成文件.zip", rememberArchivePosition(""),
                    retry = { error("Unexpected refresh") }, exit = { error("Unexpected exit") })
            }
        }
    }

    private fun awaitText(value: String) {
        screen.waitUntil(timeoutMillis = 10_000) {
            screen.onAllNodesWithText(value, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun inspectSearchResultAndLocateItsFolder() {
        fixture(listOf(
            ArchiveItem("课程/毕业设计.pdf", 123, false, 60, 1_700_000_000_000, 42, 8),
            ArchiveItem("其他/笔记.md", 13, false, 10)
        ), ThemeMode.AMOLED)
        awaitText("课程")
        screen.onNode(hasSetTextAction()).performTextInput("ext:pdf")
        awaitText("毕业设计")
        screen.onNodeWithText("毕业设计", substring = true).performClick()
        awaitText("定位到所在目录")
        screen.onNodeWithText("定位到所在目录").performClick()
        awaitText("根目录")
        screen.onNodeWithText("课程").assertIsDisplayed()
        screen.onNodeWithText("毕业设计", substring = true).assertIsDisplayed()
        screen.onNodeWithText("根目录").performClick()
        awaitText("其他")
        screen.onNodeWithText("其他").assertIsDisplayed()
    }

    @Test fun navigateFullPagesWithAOneItemTail() {
        fixture(List(81) { i ->
            ArchiveItem("文件" + i.toString().padStart(3, '0') + ".md", 4, false, 3)
        }, ThemeMode.LIGHT)
        awaitText("1 / 2")
        screen.onNodeWithContentDescription("下一页").performClick()
        awaitText("文件080")
        screen.onNodeWithText("文件080", substring = true).assertIsDisplayed()
        screen.onNodeWithContentDescription("上一页").performClick()
        awaitText("文件000")
        screen.onNodeWithText("文件000", substring = true).assertIsDisplayed()
    }
}
