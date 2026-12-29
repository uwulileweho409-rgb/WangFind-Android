package com.wangfind.android.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangfind.android.sameActionTarget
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

    // The same two rows and directory shape as the share -> rename AVD journey.
    // No path is opened. Actions end at the UI boundary, including the share.
    private fun homeAfterArrival() = base.run {
        val folder = "$path/WangFindJourney-5a17beef"
        val fresh = items[0].copy(
            path = "$folder/base-5a17beef.txt", name = "base-5a17beef.txt", ext = "txt",
            mime = "text/plain", source = "下载", identity = "1:27", id = 27,
        )
        val history = items[1].copy(
            path = "$folder/history-5a17beef.pdf", name = "history-5a17beef.pdf",
            baseline = true, identity = "1:26", id = 26,
        )
        copy(items = listOf(fresh, history), favorites = emptyList(), listingGeneration = 8)
    }

    private fun openHomeMenu() {
        compose.onNodeWithContentDescription("base-5a17beef.txt 的更多操作").assertIsDisplayed().performClick()
        compose.onNodeWithText("${base.path}/WangFindJourney-5a17beef/base-5a17beef.txt").assertIsDisplayed()
    }

    // Android 12 Robolectric can repeatedly remeasure a focused Material dialog's
    // wrap-content window. Observe the real, placed dialog nodes on bounded frames
    // instead of requiring the entire window manager to stop scheduling traversals.
    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    private fun hostNameForm(initial: String, replacement: String?, finish: (() -> Unit)?) {
        fun frame() {
            compose.mainClock.advanceTimeByFrame()
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        }
        fun nodes(): List<SemanticsNode> = compose.runOnUiThread {
            val nodes = mutableListOf<SemanticsNode>()
            fun visit(node: SemanticsNode) {
                nodes.add(node)
                node.children.forEach(::visit)
            }
            fun collect(view: android.view.View) {
                if (!view.isShown || !view.isAttachedToWindow) return
                if (view is androidx.compose.ui.platform.ViewRootForTest) {
                    visit(view.semanticsOwner.rootSemanticsNode)
                } else if (view is android.view.ViewGroup) {
                    repeat(view.childCount) { collect(view.getChildAt(it)) }
                }
            }
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                android.view.inspector.WindowInspector.getGlobalWindowViews().forEach(::collect)
            }
            nodes
        }
        fun text(node: SemanticsNode) = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        fun visible(node: SemanticsNode) = node.layoutInfo.isPlaced && !node.boundsInWindow.isEmpty
        repeat(4) { frame() }
        val current = nodes()
        assertFalse("A fresh tap was treated as stale", current.any { "文件状态已变化" in text(it) })
        val field = current.single {
            it.config.getOrNull(SemanticsActions.SetText) != null &&
                it.config.getOrNull(SemanticsProperties.EditableText)?.text == initial
        }
        assertTrue("The original filename must be visible", visible(field))
        assertEquals(true, field.config.getOrNull(SemanticsProperties.Focused))
        if (replacement != null) {
            compose.runOnUiThread {
                val set = checkNotNull(field.config[SemanticsActions.SetText].action)
                assertTrue(set(androidx.compose.ui.text.AnnotatedString(replacement)))
            }
            repeat(4) { frame() }
            assertTrue(nodes().any {
                it.config.getOrNull(SemanticsProperties.EditableText)?.text == replacement && visible(it)
            })
        }
        val button = nodes().single { "确定" in text(it) && it.config.getOrNull(SemanticsActions.OnClick) != null }
        assertTrue(visible(button))
        assertNull(button.config.getOrNull(SemanticsProperties.Disabled))
        if (finish != null) finish() else compose.runOnUiThread {
            assertTrue(checkNotNull(button.config[SemanticsActions.OnClick].action).invoke())
        }
        repeat(4) { frame() }
    }

    private fun withNameForm(
        option: String = "重命名",
        initial: String = "base-5a17beef.txt",
        replacement: String? = "final-5a17beef.txt",
        finish: (() -> Unit)? = null,
    ) {
        val menu = compose.onNodeWithText(option).performScrollTo().assertIsDisplayed()
        // A selected filename keeps the field active. Advance the transition, edit and
        // dismissal explicitly instead of waiting for all editor animations to finish.
        val clock = compose.mainClock
        clock.autoAdvance = false
        try {
            menu.performClick()
            clock.advanceTimeBy(320L)
            if (android.os.Build.VERSION.SDK_INT >= 29 && System.getProperty("wfHostScreens") != null) {
                hostNameForm(initial, replacement, finish)
                return
            }
            compose.waitForIdle()
            compose.onNodeWithText("文件状态已变化").assertDoesNotExist()
            val field = compose.onNode(hasSetTextAction() and hasText(initial)).assertIsDisplayed().assertIsFocused()
            if (replacement != null) {
                field.performTextReplacement(replacement)
                clock.advanceTimeBy(160L)
                compose.onNode(hasSetTextAction() and hasText(replacement)).assertIsDisplayed()
            }
            compose.onNodeWithText("确定").assertIsEnabled()
            if (finish != null) finish() else compose.onNodeWithText("确定").performClick()
            clock.advanceTimeBy(320L)
        } finally {
            clock.autoAdvance = true
        }
    }

    @Test fun aNewHomeMenuAfterShareAndAnEqualRefreshRenamesTheCurrentInstance() {
        var scene by mutableStateOf(homeAfterArrival())
        val original = scene.items.first()
        compose.setContent { WangFindApp(scene) { sent += it } }
        openHomeMenu()
        compose.onNodeWithText("分享").assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(listOf(Action.Do(Op.SHARE, listOf(original))), sent)
            assertSame(original, (sent.single() as Action.Do).entries.single())
            scene = scene.copy(items = scene.items.map { it.copy() }, listingGeneration = 9)
        }
        compose.runOnIdle {
            assertEquals(original, scene.items.first())
            assertNotSame(original, scene.items.first())
        }
        // A new tap after the refresh must not inherit an old LazyGrid item's callback.
        openHomeMenu()
        withNameForm()
        compose.runOnIdle {
            assertEquals(2, sent.size)
            val rename = sent.last() as Action.Do
            assertEquals(Action.Do(Op.RENAME, listOf(scene.items.first()), "final-5a17beef.txt"), rename)
            assertTrue(scene.items.first().sameActionTarget(rename.entries.single()))
            assertEquals(original.identity, rename.entries.single().identity)
        }
    }

    @Test fun newShareTapsOnTheOpenMenuKeepTheOriginalFileDespiteIndexBookkeeping() {
        var scene by mutableStateOf(homeAfterArrival())
        compose.setContent { WangFindApp(scene) { sent += it } }
        for (delta in listOf(0L, 1000L)) {
            val before = scene.items.first()
            val fresh = before.copy(confirmed = before.confirmed + delta)
            openHomeMenu()
            compose.runOnIdle {
                scene = scene.copy(
                    items = listOf(fresh, scene.items.last()), listingGeneration = scene.listingGeneration + 1,
                )
            }
            compose.onNodeWithText("分享").assertIsDisplayed().performClick()
            compose.runOnIdle {
                val selected = (sent.single() as Action.Do).entries.single()
                assertEquals(Action.Do(Op.SHARE, listOf(before)), sent.single())
                assertNotSame(fresh, selected)
                assertTrue(selected.sameActionTarget(fresh))
                sent.clear()
            }
        }
    }

    @Test fun aCapturedShareCallbackNeverFollowsAReissuedRow() {
        var scene by mutableStateOf(homeAfterArrival())
        val before = scene.items.first()
        compose.setContent { WangFindApp(scene) { sent += it } }
        openHomeMenu()
        val oldTap = checkNotNull(compose.onNodeWithText("分享").fetchSemanticsNode()
            .config[SemanticsActions.OnClick].action)
        compose.runOnIdle { scene = scene.copy(items = scene.items.map { it.copy() }, listingGeneration = 9) }
        compose.runOnIdle { oldTap() }
        compose.runOnIdle {
            assertSame(before, (sent.single() as Action.Do).entries.single())
            assertNotSame(scene.items.first(), (sent.single() as Action.Do).entries.single())
        }
    }

    @Test fun aReissuedRowUsableForShareCannotSilentlyRetargetDelete() {
        var scene by mutableStateOf(homeAfterArrival())
        compose.setContent { WangFindApp(scene) { sent += it } }
        openHomeMenu()
        compose.runOnIdle { scene = scene.copy(items = scene.items.map { it.copy() }, listingGeneration = 9) }
        compose.onNodeWithText("删除").assertIsDisplayed().performClick()
        compose.onNodeWithText("移入回收站").assertIsDisplayed()
        compose.runOnIdle { scene = scene.copy(items = scene.items.map { it.copy(identity = "3:122") }) }
        compose.onNodeWithText("文件状态已变化").assertIsDisplayed()
        compose.runOnIdle { assertTrue(sent.isEmpty()) }
    }

    @Test fun aFreshRenameTapAfterPassiveHomeReconfirmationKeepsTheConfirmedSource() {
        var scene by mutableStateOf(homeAfterArrival())
        val original = scene.items.first()
        val refreshed = original.copy(confirmed = original.confirmed + 1000)
        compose.setContent { WangFindApp(scene) { sent += it } }
        openHomeMenu()
        compose.onNodeWithText("分享").assertIsDisplayed().performClick()
        compose.runOnIdle { assertSame(original, (sent.single() as Action.Do).entries.single()) }
        openHomeMenu()
        compose.runOnIdle {
            scene = scene.copy(items = listOf(refreshed, scene.items.last()), listingGeneration = 9)
        }
        withNameForm()
        compose.runOnIdle {
            assertEquals(listOf(
                Action.Do(Op.SHARE, listOf(original)),
                Action.Do(Op.RENAME, listOf(original), "final-5a17beef.txt"),
            ), sent)
            assertSame(original, (sent.last() as Action.Do).entries.single())
        }
    }

    @Test fun aFreshExtractTapAfterAnEqualSearchRefreshKeepsTheSelectedArchive() {
        val zip = base.items[2].copy(identity = "1:48", id = 48)
        val refreshed = zip.copy()
        var scene by mutableStateOf(base.copy(
            page = Page.SEARCH, query = "ext:zip", items = listOf(zip), listingGeneration = 8,
        ))
        compose.setContent { WangFindApp(scene) { sent += it } }
        compose.onNodeWithContentDescription("${zip.name} 的更多操作").assertIsDisplayed().performClick()
        compose.onNodeWithText(zip.path).assertIsDisplayed()
        compose.runOnIdle { scene = scene.copy(items = listOf(refreshed), listingGeneration = 9) }
        val folder = zip.name.removeSuffix(".zip")
        withNameForm("解压到新文件夹", initial = folder, replacement = null)
        compose.runOnIdle {
            assertEquals(listOf(Action.Do(Op.UNZIP, listOf(refreshed), folder)), sent)
            assertSame(zip, (sent.single() as Action.Do).entries.single())
        }
    }

    @Test fun aPreviouslyCapturedMenuCallbackCannotOpenRenameForANewHomeInstance() {
        var scene by mutableStateOf(homeAfterArrival())
        compose.setContent { WangFindApp(scene) { sent += it } }
        openHomeMenu()
        val oldTap = checkNotNull(compose.onNodeWithText("重命名").performScrollTo()
            .fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        compose.runOnIdle { scene = scene.copy(items = scene.items.map { it.copy(identity = "1:129") }, listingGeneration = 9) }
        compose.runOnIdle { oldTap() }
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
        compose.onNodeWithText("确定").assertDoesNotExist()
        compose.runOnIdle { assertTrue(sent.isEmpty()) }
    }

    @Test fun aHomeMenuCannotBecomeARenameForAnUnprovenOrDifferentTarget() {
        val initial = homeAfterArrival()
        val original = initial.items.first()
        var scene by mutableStateOf(initial)
        compose.setContent { WangFindApp(scene) { sent += it } }
        for ((before, after) in listOf(
            original to original.copy(id = 28, root = "/card"),
            original to original.copy(identity = "1:28"),
            original.copy(id = 0) to original.copy(id = 0, identity = "1:58"),
            original to original.copy(identity = ""),
        )) {
            compose.runOnIdle {
                scene = scene.copy(items = listOf(before), listingGeneration = scene.listingGeneration + 1)
            }
            openHomeMenu()
            compose.runOnIdle {
                scene = scene.copy(items = listOf(after), listingGeneration = scene.listingGeneration + 1)
            }
            // A changed menu can already be blocked. If it still offers rename, the
            // transition must reject the target before opening an editable form.
            if (compose.onAllNodesWithText("重命名").fetchSemanticsNodes().isNotEmpty()) {
                compose.onNodeWithText("重命名").performScrollTo().performClick()
            }
            compose.onNodeWithText("文件状态已变化").assertIsDisplayed()
            compose.onNode(hasSetTextAction()).assertDoesNotExist()
            compose.onNodeWithText("返回列表").performClick()
            compose.runOnIdle { assertTrue(sent.isEmpty()) }
        }
    }

    @Test fun aHomeRenameAlreadyBeingEditedCannotFollowEvenAnEqualLookingReplacement() {
        var scene by mutableStateOf(homeAfterArrival())
        compose.setContent { WangFindApp(scene) { sent += it } }
        for (identity in listOf("2:27", "1:28")) {
            openHomeMenu()
            withNameForm {
                compose.runOnUiThread {
                    val replacement = scene.items.first().copy(identity = identity)
                    scene = scene.copy(
                        items = listOf(replacement, scene.items.last()),
                        listingGeneration = scene.listingGeneration + 1,
                    )
                }
            }
            compose.onNodeWithText("确定").assertDoesNotExist()
            compose.onNodeWithText("文件状态已变化").assertIsDisplayed()
            compose.onNodeWithText("返回列表").performClick()
            compose.runOnIdle { assertTrue(sent.isEmpty()) }
        }
    }

    @Test fun revokingAccessDuringHomeRenameDiscardsTheDialogEvenAfterRegrant() {
        val granted = homeAfterArrival()
        var scene by mutableStateOf(granted)
        compose.setContent { WangFindApp(scene) { sent += it } }
        openHomeMenu()
        withNameForm {
            compose.runOnUiThread { scene = scene.copy(granted = false, roots = emptyMap(), items = emptyList()) }
        }
        compose.onNodeWithText("授权访问文件").assertExists()
        compose.onNodeWithText("确定").assertDoesNotExist()
        compose.runOnIdle { scene = granted.copy(listingGeneration = 9) }
        compose.onNodeWithContentDescription("base-5a17beef.txt 的更多操作").assertIsDisplayed()
        compose.onNodeWithText("确定").assertDoesNotExist()
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
        compose.runOnIdle { assertTrue(sent.isEmpty()) }
    }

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

    @Test fun staleSelectionReturnsToTheCountAndToolsWhenItStartedAtTheTop() {
        val files = designData(Page.FILES)
        val rows = List(24) { i ->
            val name = "entry-$i.txt"
            item.copy(path = "${files.path}/$name", name = name, pending = false, identity = "1:$i")
        }
        var scene by mutableStateOf(files.copy(items = rows))
        compose.setContent {
            WangFindApp(scene) {
                if (it is Action.Select) scene = scene.copy(selected = it.paths) else sent += it
            }
        }
        compose.onNodeWithText("24 项").assertIsDisplayed()
        compose.onNodeWithText(rows.first().name).performTouchInput { longClick() }
        compose.onNodeWithText("删除").performClick()
        compose.onNodeWithText("移入回收站").assertIsDisplayed()
        compose.runOnIdle {
            val replacement = rows.first().copy(identity = "2:0", size = 35L)
            scene = scene.copy(items = listOf(replacement) + rows.drop(1), selected = emptySet(),
                listingGeneration = scene.listingGeneration + 1)
        }
        compose.onNodeWithText("文件状态已变化").assertIsDisplayed()
        compose.onNodeWithText("返回列表").performClick()
        compose.onNodeWithText("24 项").assertIsDisplayed()
        compose.onNodeWithText("多选").assertIsDisplayed()
        compose.onNodeWithText(rows.first().name).assertIsDisplayed()
        compose.runOnIdle { assertTrue(sent.none { it is Action.Do }) }
    }

    @Test fun endingSelectionDoesNotJumpFromTheLastFileToTheHeader() {
        val files = designData(Page.FILES)
        val rows = List(40) { i ->
            val name = "row-$i.txt"
            item.copy(path = "${files.path}/$name", name = name, pending = false, identity = "2:$i")
        }
        var scene by mutableStateOf(files.copy(items = rows))
        compose.setContent {
            WangFindApp(scene) {
                if (it is Action.Select) scene = scene.copy(selected = it.paths) else sent += it
            }
        }
        compose.onNodeWithTag("wangfind-content").performScrollToIndex(rows.size)
        compose.onNodeWithText(rows.last().name).assertIsDisplayed().performTouchInput { longClick() }
        compose.onNodeWithContentDescription("取消选择").performClick()
        compose.onNodeWithText("40 项").assertIsNotDisplayed()
        compose.onNodeWithText(rows.last().name).assertIsDisplayed()
    }

    @Test fun deleteConfirmationCannotFollowAnEqualLookingReplacement() {
        val original = item.copy(pending = false, identity = "1:12")
        var scene by mutableStateOf(base.copy(
            page = Page.FILES, items = listOf(original), selected = setOf(original.path),
        ))
        compose.setContent { WangFindApp(scene) { sent += it } }
        compose.onNodeWithText("删除").performClick()
        compose.onNodeWithText("移入回收站").assertIsDisplayed()
        // A sibling or an object allocation changes no authorization. A
        // replacement of the same size, name and timestamp has a new inode.
        compose.runOnIdle {
            val sibling = original.copy(path = "/synthetic/other", name = "other", identity = "1:13")
            scene = scene.copy(items = listOf(original.copy(), sibling))
        }
        compose.onNodeWithText("移入回收站").assertIsDisplayed()
        compose.runOnIdle { scene = scene.copy(items = listOf(original.copy(identity = "1:81"))) }
        compose.onNodeWithText("移入回收站").assertDoesNotExist()
        compose.onNodeWithText("文件状态已变化").assertIsDisplayed()
        compose.onNodeWithText("返回列表").performClick()
        compose.runOnIdle { assertTrue(sent.isEmpty()) }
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
