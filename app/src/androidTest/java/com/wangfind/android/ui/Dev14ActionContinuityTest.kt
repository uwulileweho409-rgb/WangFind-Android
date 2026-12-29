package com.wangfind.android.ui

import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangfind.android.model.Action
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Op
import com.wangfind.android.model.Page
import com.wangfind.android.model.Sort
import com.wangfind.android.ops.TrashEntry
import com.wangfind.android.storage.Browser
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real Compose menus and dialogs, synthetic list deliveries. No operation leaves the UI sink. */
@RunWith(AndroidJUnit4::class)
class Dev14ActionContinuityTest {
    @get:Rule val compose = createComposeRule()
    private val base = designData(Page.SEARCH)
    private fun report(number: Int, folder: String = "Download"): Entry {
        val name = "report-${number.toString().padStart(3, '0')}.pdf"
        return base.items.first().copy(
            path = "/synthetic/$folder/$name", name = name, identity = "7:${100 + number}",
            id = number + 1L, confirmed = 1_710_000_000_000L, size = 8192L + number,
        )
    }

    private val target = report(1)
    private val receipt = Browser.trash(TrashEntry(
        id = "8df52ef6-f852-488c-94ed-6f42e3f78df1", original = File(target.path),
        trashedAt = 1_720_000_000_000L, directory = false, size = target.size, receiptPairIntact = true,
    ))
    private var scene by mutableStateOf(base.copy(
        items = listOf(target), query = "report", favorites = emptyList(), listingGeneration = 1,
    ))
    private val sent = mutableListOf<Action.Do>()

    private fun mount(page: Page = Page.SEARCH, first: Entry = target) {
        scene = scene.copy(page = page, query = if (page == Page.SEARCH) "report" else "", items = listOf(first))
        compose.setContent {
            RenderViewport(Viewport(393, 786)) {
                WangFindApp(scene) { action ->
                    when (action) {
                        is Action.Do -> sent.add(action)
                        is Action.ApplyFilter -> scene = scene.copy(filter = action.filter)
                        is Action.Select -> scene = scene.copy(selected = action.paths)
                        else -> Unit
                    }
                }
            }
        }
    }

    // Force a separate composition even for two consecutive deliveries in a test.
    private fun publish(items: List<Entry>, more: Boolean = false, loading: Boolean = false, sort: Sort = scene.sort) {
        compose.runOnIdle {
            scene = scene.copy(
                items = items, more = more, loading = loading, sort = sort,
                listingGeneration = scene.listingGeneration + 1,
            )
        }
        compose.waitForIdle()
    }

    private fun tap(label: String) {
        compose.onNodeWithText(label).assertIsDisplayed().assertIsEnabled().performClick()
    }

    private fun capture(label: String) = checkNotNull(compose.onNodeWithText(label)
        .assertIsDisplayed().assertIsEnabled().fetchSemanticsNode().config[SemanticsActions.OnClick].action)

    private fun menu(item: Entry = target) {
        compose.onNodeWithContentDescription("${item.name} 的更多操作").assertIsDisplayed().performClick()
        compose.onNodeWithText(if (scene.page == Page.TRASH) "永久删除" else "删除").assertIsDisplayed()
    }

    private fun askToTrash() {
        tap("删除")
        compose.onNodeWithText("将 1 项移入回收站？").assertIsDisplayed()
    }

    private fun assertDelivery(op: Op, item: Entry, count: Int = 1, name: String = "") {
        compose.runOnIdle {
            assertEquals("Each interaction must submit once", count, sent.size)
            val command = sent.last()
            assertEquals(op, command.op)
            assertEquals(name, command.name)
            // Index bookkeeping is not a physical version. Check every other field,
            // including the original path and time for a trash receipt.
            assertEquals(item, command.entries.single().copy(id = item.id, confirmed = item.confirmed))
        }
    }

    @Test fun ordinarySearchMenuSurvivesAReorderedPageAndAnOffPageTarget() {
        mount()
        menu()
        publish(listOf(report(2), target.copy(confirmed = target.confirmed + 1)), more = true)
        publish(listOf(report(2), report(3)))
        askToTrash()
        tap("移入回收站")
        assertDelivery(Op.TRASH, target)
    }

    @Test fun confirmationSurvivesReissueSortLoadingAndAPageWithoutItsTarget() {
        mount()
        menu()
        askToTrash()
        publish(listOf(target.copy()))
        compose.onNodeWithText("移入回收站").assertIsDisplayed()
        publish(emptyList(), loading = true, sort = Sort.NAME)
        compose.onNodeWithText("移入回收站").assertIsDisplayed()
        publish((2..73).map { report(it) }, more = true)
        compose.runOnIdle {
            assertEquals(Sort.NAME, scene.sort)
            assertTrue(scene.items.none { it.path == target.path })
            assertTrue(sent.isEmpty())
        }
        tap("移入回收站")
        assertDelivery(Op.TRASH, target)
    }

    @Test fun confirmWhileSearchListIsTemporarilyEmptyAndLoading() {
        mount()
        menu()
        askToTrash()
        publish(emptyList(), loading = true)
        tap("移入回收站")
        assertDelivery(Op.TRASH, target)
    }

    @Test fun homeAndDocumentCategoryUseTheSelectedFileAfterBackgroundDeliveries() {
        mount(Page.HOME)
        menu()
        publish(listOf(target.copy()))
        tap("复制")
        assertDelivery(Op.COPY, target)
        tap("文档")
        compose.runOnIdle { assertEquals("文档", scene.filter.kind) }
        menu()
        askToTrash()
        publish(listOf(report(2)))
        tap("移入回收站")
        assertDelivery(Op.TRASH, target, 2)
    }

    @Test fun nativeDirectoryCutKeepsItsUnindexedSourceWhenTheMenuIsOpen() {
        val native = target.copy(id = 0, confirmed = 0)
        mount(Page.FILES, native)
        menu(native)
        publish(listOf(native.copy(), report(2).copy(id = 0)))
        tap("剪切")
        assertDelivery(Op.CUT, native)
    }

    @Test fun recentAccessCopyDoesNotDependOnStillBeingListed() {
        val recent = target.copy(id = 0)
        mount(Page.RECENT, recent)
        menu(recent)
        publish(listOf(report(2)))
        tap("复制")
        assertDelivery(Op.COPY, recent)
    }

    @Test fun renameFromAnOpenMenuWhileTheTargetDropsOutOfSearchResults() {
        mount()
        menu()
        publish(listOf(report(2)))
        val rename = compose.onNodeWithText("重命名").performScrollTo().assertIsDisplayed()
        val newName = "revised.pdf"
        val clock = compose.mainClock
        clock.autoAdvance = false
        try {
            rename.performClick()
            clock.advanceTimeBy(320L)
            if (Build.VERSION.SDK_INT >= 29 && System.getProperty("wfHostScreens") != null) {
                compose.editFocusedHostDialog(target.name, newName)
            } else {
                compose.onNode(hasSetTextAction() and hasText(target.name))
                    .assertIsDisplayed().assertIsFocused().performTextReplacement(newName)
                clock.advanceTimeBy(160L)
                compose.onNode(hasSetTextAction() and hasText(newName)).assertIsDisplayed()
                tap("确定")
            }
            clock.advanceTimeBy(320L)
        } finally {
            clock.autoAdvance = true
        }
        assertDelivery(Op.RENAME, target, name = newName)
    }

    @Test fun receiptStillAllowsRestoreAfterAnUnrelatedListingTakesItsPlace() {
        mount(Page.TRASH, receipt)
        menu(receipt)
        publish(listOf(receipt.copy()))
        publish(emptyList())
        tap("还原")
        assertDelivery(Op.RESTORE, receipt)
    }

    @Test fun purgeConfirmationRetainsTheReceiptAfterAnotherPageIsDelivered() {
        mount(Page.TRASH, receipt)
        menu(receipt)
        tap("永久删除")
        compose.onNodeWithText("永久删除 1 项？").assertIsDisplayed()
        publish(listOf(receipt.copy()))
        publish(emptyList())
        compose.runOnIdle { assertTrue(sent.isEmpty()) }
        tap("永久删除")
        assertDelivery(Op.PURGE, receipt)
    }

    private fun confirmAfterHiddenTabRename(page: Page, item: Entry, op: Op) {
        // Both targets belong to Download. The last Files tab points at Documents.
        scene = scene.copy(tab = 1, path = scene.tabs[1])
        mount(page, item)
        menu(item)
        val purge = op == Op.PURGE
        val title = if (purge) "永久删除 1 项？" else "将 1 项移入回收站？"
        val confirm = if (purge) "永久删除" else "移入回收站"
        tap(if (purge) "永久删除" else "删除")
        compose.onNodeWithText(title).assertIsDisplayed()
        val previousTap = capture(confirm)
        compose.runOnIdle {
            // A physical rename in another window only remaps the hidden Files tab.
            val renamed = "/synthetic/RenamedDocuments"
            scene = scene.copy(path = renamed, tabs = listOf(scene.tabs.first(), renamed))
        }
        compose.onNodeWithText(title).assertIsDisplayed()
        compose.runOnIdle { assertTrue(sent.isEmpty()) }
        tap(confirm)
        compose.runOnIdle { previousTap() }
        assertDelivery(op, item)
        compose.onNodeWithText(title).assertDoesNotExist()
    }

    @Test fun searchConfirmationSurvivesAnUnrelatedHiddenTabRename() =
        confirmAfterHiddenTabRename(Page.SEARCH, target, Op.TRASH)

    @Test fun purgeConfirmationSurvivesAnUnrelatedHiddenTabRename() =
        confirmAfterHiddenTabRename(Page.TRASH, receipt, Op.PURGE)

    @Test fun changedReceiptAtTheSameSlotInvalidatesConfirmationAndItsCallback() {
        mount(Page.TRASH, receipt)
        menu(receipt)
        tap("永久删除")
        compose.onNodeWithText("永久删除 1 项？").assertIsDisplayed()
        val old = capture("永久删除")
        publish(listOf(receipt.copy(seen = receipt.seen + 1000L)))
        compose.onNodeWithText("永久删除 1 项？").assertDoesNotExist()
        compose.runOnIdle { old() }
        compose.runOnIdle { assertTrue(sent.isEmpty()) }
    }

    @Test fun samePathSameSizeSameTimeReplacementRetiresTheOldConfirmation() {
        mount()
        menu()
        askToTrash()
        val old = capture("移入回收站")
        publish(listOf(target.copy(identity = "7:991")))
        compose.onNodeWithText("移入回收站").assertDoesNotExist()
        publish(emptyList())
        compose.onNodeWithText("移入回收站").assertDoesNotExist()
        compose.runOnIdle { old() }
        compose.runOnIdle { assertTrue(sent.isEmpty()) }
    }

    @Test fun closedMenuAndCancelledConfirmationDoNotReviveOnAnIdenticalReopen() {
        mount()
        menu()
        val oldCopy = capture("复制")
        askToTrash()
        val oldConfirm = capture("移入回收站")
        tap("取消")
        compose.onNodeWithText("移入回收站").assertDoesNotExist()
        menu()
        askToTrash()
        compose.runOnIdle { oldCopy(); oldConfirm() }
        compose.runOnIdle { assertTrue(sent.isEmpty()) }
        tap("移入回收站")
        assertDelivery(Op.TRASH, target)
    }

    @Test fun twoFastTapsOnTheSameConfirmationDispatchExactlyOnce() {
        mount()
        menu()
        askToTrash()
        val click = capture("移入回收站")
        compose.runOnIdle { click(); click() }
        assertDelivery(Op.TRASH, target)
        compose.onNodeWithText("移入回收站").assertDoesNotExist()
    }

    @Test fun oneHundredDistinctMenusWithBackgroundRefreshEachCompleteExactlyOnce() {
        mount()
        repeat(100) { index ->
            val file = report(index + 1)
            if (index > 0) publish(listOf(file))
            menu(file)
            publish(listOf(file.copy(confirmed = file.confirmed + index + 1)))
            askToTrash()
            compose.runOnIdle { assertEquals(index, sent.size) }
            tap("移入回收站")
            assertDelivery(Op.TRASH, file, index + 1)
        }
        compose.runOnIdle {
            val unique = sent.map { it.entries.single().path }.toSet().size
            assertEquals(100, sent.size)
            assertEquals(100, unique)
            println("WF_UI_ACTIONS op=trash submitted=${sent.size} distinct=$unique")
        }
    }
}
