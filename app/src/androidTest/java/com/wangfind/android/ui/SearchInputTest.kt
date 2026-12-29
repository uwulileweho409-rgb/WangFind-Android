package com.wangfind.android.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangfind.android.model.Action
import com.wangfind.android.model.Filter
import com.wangfind.android.model.Op
import com.wangfind.android.model.Page
import com.wangfind.android.model.UiState
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic UI events and a controlled Compose clock. No device speed is inferred here. */
@RunWith(AndroidJUnit4::class)
class SearchInputTest {
    @get:Rule val compose = createComposeRule()

    private val base = designData(Page.HOME)
    private val old = base.items[0]
    private val latest = base.items[1]
    private val initial = base.copy(page = Page.SEARCH, query = "b", items = listOf(old))
    private val sent = mutableListOf<Action>()

    private fun controls(): Map<String, Float> {
        val targets = mapOf(
            "input" to hasContentDescription("搜索文件"),
            "filters" to hasContentDescription("筛选条件"),
            "size" to hasText("大小"),
            "title" to hasText("搜索结果"),
            "view" to hasContentDescription("显示与选择"),
        )
        return targets.mapValues { (_, matcher) ->
            compose.onNode(matcher).assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
        }
    }

    private fun assertStable(anchor: Map<String, Float>) {
        val now = controls()
        for ((key, top) in anchor) assertEquals(key, top, now.getValue(key), 1f)
    }

    private fun noPreviousResult() {
        compose.onNodeWithText(old.name).assertDoesNotExist()
        compose.onNodeWithContentDescription("定位 ${old.name}").assertDoesNotExist()
        compose.onNodeWithContentDescription("${old.name} 的更多操作").assertDoesNotExist()
        compose.onNodeWithText("没有找到文件").assertDoesNotExist()
        compose.onNodeWithText("共 0 项").assertDoesNotExist()
    }

    @Test fun successiveChineseAndLatinEditsPreserveFocusAndOpenOnlyTheFinalResult() {
        var scene by mutableStateOf(initial)
        compose.setContent {
            WangFindApp(scene) { event ->
                sent += event
                if (event is Action.Search) {
                    // Deliberately pass the old rows until a fresh result is ready.
                    scene = scene.copy(query = event.query, loading = true)
                }
            }
        }
        val field = compose.onNodeWithContentDescription("搜索文件")
        field.performClick().assertIsFocused()
        val inputs = listOf(
            "by", "bys", "bysj", "毕", "毕业", "毕业设计", "毕业设计 pdf", "ext:pdf",
            "微信 zip", "g", "gl", "gllysl", "概", "概率", "概率论",
        )
        for (term in inputs) {
            field.performTextReplacement(term)
            val node = field.assertIsFocused().fetchSemanticsNode()
            assertEquals(term, node.config.getOrNull(SemanticsProperties.EditableText)?.text)
            noPreviousResult()
        }
        compose.runOnIdle {
            assertEquals(inputs.map { Action.Search(it) }, sent)
            scene = scene.copy(loading = false, items = listOf(latest))
        }
        field.assertIsFocused()
        compose.onNodeWithText(old.name).assertDoesNotExist()
        compose.onNodeWithText(latest.name).assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(listOf(Action.Do(Op.OPEN, listOf(latest))), sent.filterIsInstance<Action.Do>())
            assertFalse(Action.Submit in sent)
        }
    }

    @Test fun rapidFramesDoNotFlashBusyOrStaleRowsAndSlowSearchKeepsItsControls() {
        var scene by mutableStateOf(initial)
        compose.setContent {
            RenderViewport(Viewport(393, 786)) { WangFindApp(scene) { sent += it } }
        }
        compose.onNodeWithText(old.name).assertIsDisplayed()
        val oldClick = checkNotNull(compose.onNodeWithText(old.name)
            .fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        val baseline = controls()
        val clock = compose.mainClock
        clock.autoAdvance = false
        fun render(newState: UiState) {
            compose.runOnUiThread {
                scene = newState
                // Publish this synthetic external write before ticking the paused
                // clock. Neither schedule a second frame nor change the deadlines.
                Snapshot.sendApplyNotifications()
            }
            clock.advanceTimeByFrame()
            compose.waitForIdle()
            val field = compose.onNodeWithContentDescription("搜索文件").fetchSemanticsNode()
            assertEquals("The requested query must be drawn on the first frame", newState.query,
                field.config[SemanticsProperties.EditableText].text)
        }
        try {
            for (query in listOf("by", "bys", "bysj", "毕", "毕业", "g", "概", "概率")) {
                render(initial.copy(query = query, loading = true))
                assertStable(baseline)
                noPreviousResult()
                compose.runOnUiThread {
                    oldClick()
                    assertTrue("A retired row delivered an action", sent.isEmpty())
                }
                compose.onNodeWithText("正在搜索").assertDoesNotExist()
                compose.onNodeWithText("正在加载").assertDoesNotExist()
                compose.onNodeWithText("搜索中").assertDoesNotExist()
            }
            clock.advanceTimeBy(80L)
            compose.onNodeWithText("正在搜索").assertDoesNotExist()
            clock.advanceTimeBy(80L)
            compose.onNodeWithText("正在搜索").assertIsDisplayed()
            noPreviousResult()
            assertStable(baseline)
            render(initial.copy(query = "概率论", loading = true))
            compose.onNodeWithText("正在搜索").assertDoesNotExist()
            render(initial.copy(query = "概率论", items = listOf(latest)))
            compose.onNodeWithText(latest.name).assertIsDisplayed()
            assertStable(baseline)
            clock.advanceTimeBy(240L)
            compose.onNodeWithText("正在搜索").assertDoesNotExist()
            compose.onNodeWithText("共 1 项").assertIsDisplayed()
        } finally {
            clock.autoAdvance = true
        }
        compose.runOnIdle { assertTrue(sent.isEmpty()) }
    }

    @Test fun pagingPreservesVerifiedRowsButChangingFilterHidesThemUntilConfirmed() {
        var scene by mutableStateOf(initial)
        compose.setContent { WangFindApp(scene) { sent += it } }
        compose.onNodeWithText(old.name).assertIsDisplayed()
        compose.runOnIdle { scene = scene.copy(loading = true) }
        compose.onNodeWithText(old.name).assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(listOf(Action.Do(Op.OPEN, listOf(old))), sent)
            scene = scene.copy(filter = Filter(kind = "图片"))
        }
        noPreviousResult()
        compose.runOnIdle {
            scene = scene.copy(loading = false, items = emptyList())
        }
        compose.onNodeWithText("没有匹配的文件").assertIsDisplayed()
        compose.onNodeWithText("正在搜索").assertDoesNotExist()
        compose.onNodeWithText("清除筛选").performClick()
        compose.runOnIdle { assertEquals(Action.ApplyFilter(Filter()), sent.last()) }
    }

    @Test fun aFreshQueryResetsTheAnchorEvenWhenItSharesRowsWithTheOldPage() {
        val rows = List(90) { n ->
            val name = "毕业设计$n.pdf"
            old.copy(name = name, path = "${base.path}/$name")
        }
        var scene by mutableStateOf(initial.copy(query = "毕", items = rows.take(72)))
        compose.setContent { WangFindApp(scene) { sent += it } }
        compose.onNodeWithTag("wangfind-content").performScrollToIndex(43)
        compose.onNodeWithText(rows[43].name).assertIsDisplayed()
        compose.runOnIdle { scene = scene.copy(items = rows) }
        compose.onNodeWithText(rows[43].name).assertIsDisplayed()
        compose.onNodeWithText(rows.first().name).assertDoesNotExist()
        // An immediate in-memory hit skips the loading composition, so stable path keys alone
        // would otherwise preserve the old scroll anchor instead of showing the best match.
        compose.runOnIdle { scene = scene.copy(query = "毕业") }
        compose.onNodeWithText(rows.first().name).assertIsDisplayed()
        compose.onNodeWithText(rows[43].name).assertDoesNotExist()
        compose.onNodeWithContentDescription("定位 ${rows.first().name}").performClick()
        compose.onNodeWithText(rows.first().name).performClick()
        compose.runOnIdle {
            assertEquals(listOf(Op.LOCATE, Op.OPEN).map { Action.Do(it, listOf(rows.first())) }, sent)
        }
    }

    @Test fun firstKeyDispatchesImmediatelyAndClearingReturnsToTheStartOfSearchIdeas() {
        val empty = initial.copy(query = "", items = emptyList(), history = listOf("样例文档"), recordSearch = true)
        var scene by mutableStateOf(empty)
        compose.setContent {
            WangFindApp(scene) { action ->
                sent += action
                if (action is Action.Search) {
                    scene = if (action.query.isEmpty()) empty else initial.copy(query = action.query, loading = true)
                }
            }
        }
        compose.onNodeWithText("最近搜索").assertIsDisplayed()
        val field = compose.onNodeWithContentDescription("搜索文件")
        field.performTextInput("毕")
        compose.runOnIdle { assertEquals(listOf(Action.Search("毕")), sent) }
        noPreviousResult()
        compose.onNodeWithContentDescription("清空关键词").performClick()
        compose.onNodeWithText("样例文档").assertIsDisplayed()
        compose.onNodeWithTag("wangfind-content").performScrollToNode(hasText("type:图片"))
        compose.onNodeWithText("type:图片").assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(listOf("毕", "", "type:图片").map { Action.Search(it) }, sent)
        }
        noPreviousResult()
        compose.onNodeWithContentDescription("清空关键词").performClick()
        compose.onNodeWithText("最近搜索").assertIsDisplayed()
    }

    @Test fun resultsCanScrollWithoutMovingSearchToolsOrChangingTheQuery() {
        val rows = List(180) { n ->
            old.copy(name = "毕业$n.pdf", path = "${base.path}/毕业$n.pdf")
        }
        val scene = initial.copy(query = "毕业", items = rows)
        compose.setContent {
            RenderViewport(Viewport(360, 720, 150)) { WangFindApp(scene) { sent += it } }
        }
        val baseline = controls()
        compose.onNodeWithTag("wangfind-content").performScrollToNode(hasText(rows[160].name))
        compose.onNodeWithText(rows[160].name).assertIsDisplayed()
        compose.onNodeWithText(rows.first().name).assertDoesNotExist()
        assertStable(baseline)
        val input = compose.onNodeWithContentDescription("搜索文件").fetchSemanticsNode()
        assertEquals("毕业", input.config.getOrNull(SemanticsProperties.EditableText)?.text)
        compose.runOnIdle { assertTrue(sent.isEmpty()) }
    }
}
