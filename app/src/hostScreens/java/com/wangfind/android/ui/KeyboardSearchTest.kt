package com.wangfind.android.ui

import android.graphics.Insets
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangfind.android.model.*
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Real Compose controls and InputConnection, synthetic IME insets and search snapshots. */
@Config(sdk = [31])
@RunWith(AndroidJUnit4::class)
class KeyboardSearchTest {
    @get:Rule val compose = createComposeRule()
    private val root = "/synthetic"
    private val folder = "$root/Download/WangFindJourney-1234abcd"
    private val files = (0..10).map { index ->
        val name = "毕业设计-$index.pdf"
        Entry(
            path = "$folder/$name", name = name, root = root, ext = "pdf",
            kind = "文档", size = 602, modified = 1760000000000L,
        )
    }
    private var state by mutableStateOf(UiState(
        granted = true, page = Page.SEARCH, path = folder,
        roots = mapOf(root to "内部存储"), theme = ThemeMode.DARK,
    ))
    private val requests = mutableListOf<Action>()
    private var immediate = false
    private lateinit var view: View
    private val field get() = compose.onNodeWithContentDescription("搜索文件")
    private val grid get() = compose.onNodeWithTag("wangfind-content")
    private val frame get() = compose.onNodeWithTag("wf-controlled-viewport").fetchSemanticsNode().boundsInRoot

    private fun start(size: Viewport) {
        compose.setContent {
            view = LocalView.current
            RenderViewport(size) {
                WangFindApp(state) { action ->
                    requests += action
                    if (action is Action.Search) {
                        state = state.copy(
                            query = action.query, loading = !immediate,
                            items = when {
                                action.query.isEmpty() -> emptyList()
                                immediate -> files
                                else -> state.items
                            },
                        )
                    }
                }
            }
        }
        field.assertIsDisplayed().performTouchInput { click() }
        field.assertIsFocused()
    }

    private fun keyboard(size: Viewport, dp: Int) {
        val pixels = (dp * frame.width / size.width).roundToInt()
        compose.runOnIdle {
            view.dispatchApplyWindowInsets(WindowInsets.Builder()
                .setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, pixels))
                .setVisible(WindowInsets.Type.ime(), pixels > 0).build())
        }
        compose.waitForIdle()
        if (pixels > 0) {
            compose.onNodeWithText("首页").assertDoesNotExist()
            assertEquals(frame.bottom - pixels, grid.fetchSemanticsNode().boundsInRoot.bottom, 1f)
        } else compose.onNodeWithText("首页").assertIsDisplayed()
    }

    private fun type(text: String, expected: String) {
        compose.runOnIdle {
            val input = checkNotNull(view.onCreateInputConnection(EditorInfo()))
            assertTrue(input.commitText(text, 1))
        }
        field.assertTextContains(expected).assertIsFocused()
        assertEquals(Action.Search(expected), requests.last())
    }

    private fun checkFirst(size: Viewport, phase: String) {
        if (captureOption("wfCapture") == "true") compose.saveViewport("keyboard-$phase")
        val title = files.first().name
        val result = compose.onNodeWithText(title)
        assertTrue("No first hit above IME in $phase", result.isDisplayed())
        val viewport = grid.fetchSemanticsNode().boundsInRoot
        val visible = result.fetchSemanticsNode().boundsInRoot.intersect(viewport)
        val minimum = 48f * frame.width / size.width
        assertTrue("Clipped hit $visible", visible.height + 1f >= minimum)
        assertEquals(viewport.top, visible.top, 1f)
        field.assertIsFocused()
        compose.onNodeWithContentDescription("筛选条件").assertIsDisplayed()
        compose.onNodeWithContentDescription("清空关键词").assertIsDisplayed()
        val actions = listOf("定位 $title", "$title 的更多操作").map { label ->
            val button = compose.onNodeWithContentDescription(label).assertIsDisplayed().assertHasClickAction()
            val target = button.fetchSemanticsNode().touchBoundsInRoot.intersect(viewport)
            assertTrue("Clipped action $label $target in $phase", minOf(target.width, target.height) + 1 >= minimum)
            target
        }
        assertTrue(actions[0].right <= actions[1].left + 1f || actions[0].bottom <= actions[1].top + 1f)
    }

    @Config(qualifiers = "zh-rCN-w640dp-h320dp-land-xhdpi", fontScale = 2f)
    @Test fun typeDirectlyInLandscapeAndKeepFirstHitAboveTheKeyboard() {
        val size = Viewport(640, 320, 200)
        start(size)
        keyboard(size, 160)
        type("毕业", "毕业")
        compose.runOnIdle {
            assertTrue(state.loading)
            state = state.copy(loading = false, items = files.take(8))
        }
        checkFirst(size, "delayed")
        // Move without a drag event so the IME stays open. Paging must retain the file.
        grid.performScrollToIndex(7)
        compose.onNodeWithText(files[5].name).assertIsDisplayed()
        compose.runOnIdle { state = state.copy(items = files) }
        compose.onNodeWithText(files[5].name).assertIsDisplayed()
        keyboard(size, 0)
        compose.onNodeWithText(files[5].name).assertIsDisplayed()
        keyboard(size, 160)
        compose.onNodeWithText(files[5].name).assertIsDisplayed()
        immediate = true
        type("设计", "毕业设计")
        checkFirst(size, "instant")
        grid.performScrollToIndex(0)
        compose.onNodeWithText("大小").assertIsDisplayed()
        grid.performScrollToIndex(1)
        compose.onNodeWithContentDescription("显示与选择").assertIsDisplayed()
        immediate = false
        field.performTextReplacement("状态：待确认")
        compose.onNodeWithText(files.first().name).assertDoesNotExist()
        compose.runOnIdle { state = state.copy(loading = false, items = listOf(files.first().copy(pending = true))) }
        compose.onNodeWithText(PENDING_NOTICE).assertIsDisplayed()
        immediate = true
        compose.onNodeWithContentDescription("清空关键词").performTouchInput { click() }
        field.assertIsFocused()
        compose.onNodeWithText("大小").assertIsDisplayed()
        assertFalse(requests.any { it is Action.Do || it is Action.Select })
        type("毕业", "毕业")
        locate()
    }

    @Config(qualifiers = "zh-rCN-w640dp-h320dp-land-xhdpi", fontScale = 2f)
    @Test fun reopeningTheKeyboardKeepsTheSecondFileAtTheTop() {
        val size = Viewport(640, 320, 200)
        start(size)
        immediate = true
        type("毕业", "毕业")
        grid.performScrollToIndex(1)
        compose.onNodeWithText(files[1].name).assertIsDisplayed()
        if (captureOption("wfCapture") == "true") compose.saveViewport("keyboard-second-closed")
        keyboard(size, 160)
        if (captureOption("wfCapture") == "true") compose.saveViewport("keyboard-second-open")
        assertTrue("Lost the second file on IME reopen", compose.onNodeWithText(files[1].name).isDisplayed())
        compose.onNodeWithText(files.first().name).assertDoesNotExist()
        field.assertIsFocused()
    }

    private fun locate() {
        compose.onNodeWithContentDescription("定位 ${files.first().name}").assertIsDisplayed().performTouchInput { click() }
        compose.runOnIdle { assertEquals(Action.Do(Op.LOCATE, listOf(files.first())), requests.last()) }
    }

    private fun portrait(size: Viewport, keyboardHeight: Int) {
        start(size)
        keyboard(size, keyboardHeight)
        immediate = true
        type("毕业设计", "毕业设计")
        checkFirst(size, "portrait-${size.fontPercent}")
        compose.onNodeWithText("大小").assertIsDisplayed()
        compose.onNodeWithContentDescription("显示与选择").assertIsDisplayed()
        keyboard(size, 0)
        if (captureOption("wfCapture") == "true") compose.saveViewport("keyboard-restored-${size.fontPercent}")
        locate()
    }

    @Config(qualifiers = "zh-rCN-w393dp-h751dp-port-440dpi", fontScale = 1.3f)
    @Test fun portraitLarge() = portrait(Viewport(393, 751, 130), 280)

    @Config(qualifiers = "zh-rCN-w320dp-h640dp-port-xhdpi", fontScale = 2f)
    @Test fun portraitDouble() = portrait(Viewport(320, 640, 200), 280)
}
