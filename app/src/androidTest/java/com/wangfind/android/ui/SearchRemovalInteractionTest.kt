package com.wangfind.android.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangfind.android.sameActionTarget
import com.wangfind.android.model.Action
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Op
import com.wangfind.android.model.Page
import com.wangfind.android.ops.TrashEntry
import com.wangfind.android.storage.Browser
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SearchRemovalInteractionTest {
    @get:Rule val compose = createComposeRule()
    private val base = designData(Page.SEARCH)
    private fun rows(count: Int) = List(count) { i ->
        val parent = if (i % 2 == 0) "Download" else "Documents"
        val name = "paper-$i.pdf"
        base.items.first().copy(
            name = name, path = "/synthetic/$parent/$name", id = i + 1L,
            size = 125829120L + i, identity = "1:${i + 101}", confirmed = 8000L,
        )
    }
    private var scene by mutableStateOf(base.copy(
        query = "size:>100MB", items = rows(55), listingGeneration = 12, favorites = emptyList(),
    ))
    private val sent = mutableListOf<Action.Do>()

    private fun mount() {
        compose.setContent {
            WangFindApp(scene) {
                when (it) {
                    is Action.Do -> sent += it
                    is Action.Select -> scene = scene.copy(selected = it.paths)
                    else -> Unit
                }
            }
        }
    }

    private fun menu() {
        compose.onNodeWithContentDescription("paper-0.pdf 的更多操作").assertIsDisplayed().performClick()
        compose.onNodeWithText("删除").assertIsDisplayed()
    }

    private fun issue(next: List<Entry>) {
        compose.runOnIdle { scene = scene.copy(items = next, listingGeneration = scene.listingGeneration + 1) }
    }

    private fun remove(vararg indexes: Int) {
        compose.onNodeWithText("删除").assertIsDisplayed().performClick()
        compose.onNodeWithText("将 ${indexes.size} 项移入回收站？").assertIsDisplayed()
        compose.onNodeWithText("移入回收站").assertIsDisplayed().performClick()
        compose.runOnIdle {
            val command = sent.single()
            assertEquals(Op.TRASH, command.op)
            assertEquals(indexes.map { scene.items[it].path }, command.entries.map { it.path })
            assertEquals(indexes.size, command.entries.size)
            indexes.forEachIndexed { i, j -> assertTrue(command.entries[i].sameActionTarget(scene.items[j])) }
        }
    }

    @Test fun sizeFilterWith55RowsDeletesWithoutRefresh() {
        mount()
        menu()
        remove(0)
    }

    @Test fun sizeFilterWith55RowsAndEqualRequeryBeforeTap() {
        mount()
        menu()
        issue(scene.items.map { it.copy() })
        remove(0)
    }

    @Test fun regularSearchMenuAfterBackgroundReconfirmation() {
        scene = scene.copy(query = "paper")
        mount()
        menu()
        issue(scene.items.map { it.copy(confirmed = it.confirmed + 1) })
        remove(0)
    }

    @Test fun multipleFoldersAfterEqualRefreshAndPageAppend() {
        scene = scene.copy(query = "paper", items = rows(72), more = true)
        mount()
        compose.onNodeWithText("paper-0.pdf").performTouchInput { longClick() }
        compose.onNodeWithText("paper-1.pdf").performClick()
        compose.runOnIdle { assertEquals(2, scene.selected.size) }
        issue(scene.items.map { it.copy() })
        compose.runOnIdle {
            scene = scene.copy(items = scene.items + rows(81).drop(72), more = false,
                listingGeneration = scene.listingGeneration + 1)
        }
        remove(0, 1)
    }

    @Test fun capturedTapCannotFollowAReplacement() {
        mount()
        menu()
        val tap = checkNotNull(compose.onNodeWithText("删除")
            .fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        issue(scene.items.map { it.copy(identity = "9:replacement") })
        compose.runOnIdle { tap() }
        compose.onNodeWithText("文件状态已变化").assertIsDisplayed()
        compose.onNodeWithText("移入回收站").assertDoesNotExist()
        compose.runOnIdle { assertTrue(sent.isEmpty()) }
    }

    @Test fun alreadyOpenConfirmationAcceptsEqualObjectsButRejectsNewInodes() {
        mount()
        menu()
        compose.onNodeWithText("删除").performClick()
        compose.onNodeWithText("移入回收站").assertIsDisplayed()
        issue(scene.items.map { it.copy() })
        compose.onNodeWithText("移入回收站").assertIsDisplayed()
        issue(scene.items.map { it.copy(identity = "7:replacement") })
        compose.onNodeWithText("文件状态已变化").assertIsDisplayed()
        compose.onNodeWithText("移入回收站").assertDoesNotExist()
        compose.runOnIdle { assertTrue(sent.isEmpty()) }
    }

    @Test fun samePathNewInodeWhileMenuIsOpenRejectsRemoval() {
        mount()
        menu()
        issue(listOf(scene.items.first().copy(identity = "1:9981")) + scene.items.drop(1))
        compose.onNodeWithText("文件状态已变化").assertIsDisplayed()
        compose.onNodeWithText("删除").assertDoesNotExist()
        compose.runOnIdle { assertTrue(sent.isEmpty()) }
    }

    @Test fun revokingAccessDiscardsSearchConfirmation() {
        mount()
        menu()
        compose.onNodeWithText("删除").performClick()
        compose.onNodeWithText("移入回收站").assertIsDisplayed()
        compose.runOnIdle { scene = scene.copy(granted = false, items = emptyList()) }
        compose.onNodeWithText("移入回收站").assertDoesNotExist()
        compose.runOnIdle { scene = scene.copy(granted = true, items = rows(55), listingGeneration = 15) }
        compose.onNodeWithText("移入回收站").assertDoesNotExist()
        compose.runOnIdle { assertTrue(sent.isEmpty()) }
    }

    private fun openTrashMenu(): Entry {
        val item = Browser.trash(TrashEntry(
            id = "5a17beef-a115-46da-8953-666acaeb445d",
            original = File("/synthetic/Download/paper.pdf"), trashedAt = 1_700_000_000_000L,
            directory = false, size = 8192L, receiptPairIntact = true,
        ))
        scene = scene.copy(page = Page.TRASH, query = "", items = listOf(item))
        mount()
        compose.onNodeWithText(item.name).assertIsDisplayed().performClick()
        compose.onNodeWithText("永久删除").assertIsDisplayed()
        return item
    }

    @Test fun trashMenuWithReissuedReceiptRequiresConfirmationAndKeepsOriginalProof() {
        val original = openTrashMenu()
        val current = original.copy()
        issue(listOf(current))
        compose.onNodeWithText("永久删除").assertIsDisplayed().performClick()
        compose.onNodeWithText("永久删除 1 项？").assertIsDisplayed()
        compose.runOnIdle { assertTrue(sent.isEmpty()) }
        compose.onNodeWithText("永久删除").assertIsDisplayed().performClick()
        compose.runOnIdle {
            val command = sent.single()
            assertEquals(Op.PURGE, command.op)
            assertSame(original, command.entries.single())
            assertNotSame(current, command.entries.single())
        }
    }

    @Test fun trashMenuCannotPurgeSameSlotWithDifferentOriginalPath() {
        val original = openTrashMenu()
        issue(listOf(original.copy(evidence = "/synthetic/Documents/paper.pdf")))
        compose.onNodeWithText("永久删除").assertDoesNotExist()
        compose.onNodeWithText("文件状态已变化").assertIsDisplayed()
        compose.onNodeWithText("永久删除 1 项？").assertDoesNotExist()
        compose.runOnIdle { assertTrue(sent.isEmpty()) }
    }

    @Test fun searchSelectionMoreMenuKeepsBothCapturedTargetsAfterEqualRequery() {
        scene = scene.copy(items = rows(3))
        mount()
        compose.onNodeWithText("paper-0.pdf").performTouchInput { longClick() }
        compose.onNodeWithText("paper-1.pdf").performClick()
        compose.onNodeWithText("更多").assertIsDisplayed().performClick()
        compose.onNodeWithText("批量重命名").assertIsDisplayed()
        val original = scene.items
        val current = original.map { it.copy() }
        issue(current)
        // Both the toolbar and the sheet contain a delete button. Only exercise the sheet.
        compose.onNode(hasText("删除") and hasAnyAncestor(hasAnyDescendant(hasText("批量重命名"))))
            .assertIsDisplayed().performClick()
        compose.onNodeWithText("将 2 项移入回收站？").assertIsDisplayed()
        compose.runOnIdle { assertTrue(sent.isEmpty()) }
        compose.onNodeWithText("移入回收站").assertIsDisplayed().performClick()
        compose.runOnIdle {
            val command = sent.single()
            assertEquals(Op.TRASH, command.op)
            assertEquals(2, command.entries.size)
            assertSame(original[0], command.entries[0])
            assertSame(original[1], command.entries[1])
            assertNotSame(current[0], command.entries[0])
            assertNotSame(current[1], command.entries[1])
        }
    }
}
