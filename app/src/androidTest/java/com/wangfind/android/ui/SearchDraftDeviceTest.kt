package com.wangfind.android.ui

import android.text.InputType
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangfind.android.model.Action
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Filter
import com.wangfind.android.model.Op
import com.wangfind.android.model.Page
import com.wangfind.android.model.Progress
import com.wangfind.android.model.UiState
import com.wangfind.android.model.boundedSearch
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic edits. Delay the rendered snapshot independently from the synchronous action sink. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class SearchDraftDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val target = "name:life-f0afd7c6"
    private val prefix = target.take(12)
    private val initial = UiState(
        page = Page.SEARCH, granted = true, roots = mapOf("/synthetic" to "测试卷"),
        path = "/synthetic/Download", history = listOf("样例文档"),
    )
    private val visible = MutableStateFlow(initial)
    private var latest = initial
    private var publish = true
    private val sent = mutableListOf<Action>()
    private val queries get() = sent.filterIsInstance<Action.Search>().map { it.query }
    private val field get() = compose.onNodeWithContentDescription("搜索文件")

    private fun launch(): StateRestorationTester {
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            val state by visible.collectAsStateWithLifecycle()
            WangFindApp(state) { event ->
                sent += event
                if (event is Action.Search) {
                    latest = latest.copy(query = event.query.boundedSearch(), loading = true, items = emptyList())
                    if (publish) visible.value = latest
                }
            }
        }
        field.assertIsFocused()
        return restoration
    }

    private fun checkField(expected: String, cursor: Int = expected.length) {
        val props = field.assertIsDisplayed().fetchSemanticsNode().config
        assertEquals(expected, props[SemanticsProperties.EditableText].text)
        assertEquals(TextRange(cursor), props[SemanticsProperties.TextSelectionRange])
    }

    private fun connection(info: EditorInfo = EditorInfo()): InputConnection {
        val activity = compose.activity
        return compose.runOnIdle {
            checkNotNull(activity.window.decorView.findFocus()?.onCreateInputConnection(info))
        }
    }

    @Test fun literalFileFilterPreservesCommitsAndExplicitChineseComposition() {
        launch()
        val info = EditorInfo()
        val editor = connection(info)
        assertEquals(InputType.TYPE_CLASS_TEXT, info.inputType and InputType.TYPE_MASK_CLASS)
        assertEquals(InputType.TYPE_TEXT_VARIATION_FILTER, info.inputType and InputType.TYPE_MASK_VARIATION)
        assertEquals(0, info.inputType and InputType.TYPE_TEXT_FLAG_AUTO_CORRECT)
        assertEquals(EditorInfo.IME_ACTION_SEARCH, info.imeOptions and EditorInfo.IME_MASK_ACTION)
        assertNotEquals(0, info.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)
        publish = false
        val parts = listOf("name:", "life-", "f0afd", "7c6", " ", "ext:", "pdf ")
        var expected = ""
        for (part in parts) {
            compose.runOnIdle { assertTrue(editor.commitText(part, 1)) }
            expected += part
            checkField(expected)
        }
        compose.runOnIdle { assertTrue(editor.setComposingText("biye", 1)) }
        checkField(expected + "biye")
        compose.runOnIdle { assertTrue(editor.commitText("毕业", 1)) }
        compose.runOnIdle { visible.value = latest }
        checkField(expected + "毕业")
        assertEquals(expected + "毕业", queries.last())
    }

    @Test fun continuousKeyEventsReachTheCompleteQuery() {
        launch()
        val activity = compose.activity
        compose.runOnIdle {
            val map = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)
            for (event in requireNotNull(map.getEvents(target.toCharArray()))) activity.dispatchKeyEvent(event)
        }
        checkField(target)
        assertEquals((1..target.length).map { target.take(it) }, queries)
    }

    @Test fun aSnapshotOneEditBehindDoesNotRewindTheNextKey() {
        launch()
        field.performTextInput(prefix)
        checkField(prefix)
        publish = false
        val activity = compose.activity
        val keys = listOf(
            KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_F, KeyEvent.KEYCODE_D,
            KeyEvent.KEYCODE_7, KeyEvent.KEYCODE_C, KeyEvent.KEYCODE_6,
        )
        for (key in keys) {
            val previous = latest
            compose.runOnIdle {
                assertTrue(activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key)))
                activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
            }
            compose.runOnIdle { visible.value = previous }
        }
        compose.runOnIdle { visible.value = latest }
        assertEquals((prefix.length..target.length).map { target.take(it) }, queries)
        checkField(target)
    }

    @Test fun imeCommitsAccumulateBetweenVisibleUpdates() {
        launch()
        field.performTextInput(prefix)
        checkField(prefix)
        publish = false
        val editor = connection()
        for (c in target.drop(prefix.length)) {
            compose.runOnIdle { assertTrue(editor.commitText(c.toString(), 1)) }
        }
        checkField(target)
        assertEquals((prefix.length..target.length).map { target.take(it) }, queries)
        compose.runOnIdle { visible.value = latest }
        checkField(target)
    }

    @Test fun pinyinCompositionAndCursorSurviveAcknowledgementsWithoutExtraQueries() {
        launch()
        val editor = connection()
        publish = false
        compose.runOnIdle { assertTrue(editor.setComposingText("bi", 1)) }
        checkField("bi")
        compose.runOnIdle { assertTrue(editor.setComposingText("biye", 1)) }
        checkField("biye")
        compose.runOnIdle { visible.value = latest }
        compose.runOnIdle { assertTrue(editor.commitText("毕业", 1)) }
        checkField("毕业")
        compose.runOnIdle { assertTrue(editor.setSelection(1, 1)) }
        checkField("毕业", 1)
        compose.runOnIdle { assertTrue(editor.commitText("文", 1)) }
        checkField("毕文业", 2)
        compose.runOnIdle { visible.value = latest }
        checkField("毕文业", 2)
        assertEquals(listOf("bi", "biye", "毕业", "毕文业"), queries)
    }

    @Test fun realSizePresetClearHistoryAndRecreationUseTheCurrentQuery() {
        val restoration = launch()
        field.performTextInput("毕业")
        checkField("毕业")
        compose.onNodeWithText("大小").performScrollTo().performClick()
        compose.onNodeWithText("大于 100 MB").performScrollTo().performClick()
        checkField("毕业 size:>100MB")
        compose.onNodeWithContentDescription("清空关键词").performClick()
        checkField("")
        compose.onNodeWithText("样例文档").performClick()
        checkField("样例文档")
        restoration.emulateSavedInstanceStateRestore()
        checkField("样例文档")
        assertEquals(listOf("毕业", "毕业 size:>100MB", "", "样例文档"), queries)
    }

    @Test fun pastedTextDoesNotSplitASurrogateOrResubmitOverflow() {
        launch()
        val prefix = "x".repeat(1023)
        field.performTextReplacement(prefix + "📁more")
        checkField(prefix)
        field.performTextInput("y")
        field.performTextInput("z")
        checkField(prefix + "y")
        assertEquals(listOf(prefix, prefix + "y"), queries)
    }

    @Test fun supersededRowsCannotReturnEvenIfTheirResultArrivesBeforeTheLatestEcho() {
        launch()
        field.performTextInput("b")
        val old = Entry("/synthetic/by.pdf", "by.pdf", root = "/synthetic")
        val fresh = Entry("/synthetic/bys.pdf", "bys.pdf", root = "/synthetic")
        compose.runOnIdle { visible.value = latest.copy(items = listOf(old), loading = false) }
        compose.onNodeWithText(old.name).assertIsDisplayed()
        publish = false
        field.performTextInput("y")
        val intermediate = latest
        field.performTextInput("s")
        checkField("bys")
        compose.onNodeWithText(old.name).assertDoesNotExist()
        compose.runOnIdle {
            visible.value = intermediate.copy(items = listOf(old), loading = false, more = true)
        }
        checkField("bys")
        compose.onNodeWithText(old.name).assertDoesNotExist()
        compose.onNodeWithContentDescription("定位 ${old.name}").assertDoesNotExist()
        compose.onNodeWithText("共 1 项").assertDoesNotExist()
        compose.runOnIdle { visible.value = latest.copy(items = listOf(fresh), loading = false) }
        compose.onNodeWithText(fresh.name).assertIsDisplayed().performClick()
        assertEquals(listOf(Action.Do(Op.OPEN, listOf(fresh))), sent.filterIsInstance<Action.Do>())
    }

    @Test fun clearingBeforeTheFirstEchoDoesNotRestoreOldRowsOrHideTaskControls() {
        launch()
        publish = false
        field.performTextInput("毕业")
        val first = latest
        compose.onNodeWithContentDescription("清空关键词").performClick()
        checkField("")
        val file = Entry("/synthetic/毕业.pdf", "毕业.pdf", root = "/synthetic")
        compose.runOnIdle {
            visible.value = first.copy(
                items = listOf(file), loading = false, job = Progress("移动资料", fraction = .5f, ticketId = 42L),
                scan = Progress("正在建立索引", fraction = .5f), retryTicketId = 41L,
            )
        }
        checkField("")
        compose.onNodeWithText(file.name).assertDoesNotExist()
        compose.onNodeWithText("移动资料").assertIsDisplayed()
        compose.onNodeWithText("正在建立索引").assertIsDisplayed()
        compose.onNodeWithText("重试上次操作").assertIsDisplayed()
        compose.runOnIdle { visible.value = latest }
        checkField("")
        assertEquals(listOf("毕业", ""), queries)
    }

    @Test fun pendingEditsRespectExternalChangesAndCannotCrossDirectoryOrGrantBoundaries() {
        launch()
        publish = false
        field.performTextInput("旧")
        checkField("旧")
        compose.runOnIdle { visible.value = initial.copy(query = "替换", filter = Filter(kind = "文档")) }
        checkField("替换")
        field.performTextInput("词")
        checkField("替换词")
        compose.runOnIdle { visible.value = initial.copy(page = Page.FILES) }
        field.assertDoesNotExist()
        compose.runOnIdle { visible.value = initial.copy(query = "目录搜索") }
        checkField("目录搜索")
        field.performTextReplacement("未确认")
        compose.runOnIdle { visible.value = initial.copy(granted = false) }
        field.assertDoesNotExist()
        compose.runOnIdle { visible.value = initial }
        checkField("")
        assertEquals(listOf("旧", "替换词", "未确认"), queries)
    }
}
