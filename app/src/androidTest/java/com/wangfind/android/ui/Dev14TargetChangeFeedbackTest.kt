package com.wangfind.android.ui

import android.os.Build
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.AnnotatedString
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wangfind.android.Overlay
import com.wangfind.android.jobs.AlternatePaste
import com.wangfind.android.jobs.AlternatePasteControls
import com.wangfind.android.model.Action
import com.wangfind.android.model.DirectoryTarget
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Page
import com.wangfind.android.model.UiState
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise the real menu and dialog lifetimes. No request reaches a filesystem. */
@RunWith(AndroidJUnit4::class)
class Dev14TargetChangeFeedbackTest {
    @get:Rule val compose = createComposeRule()
    private val target = DirectoryTarget("/synthetic/Download/目标", "/synthetic", "test", "2:5")
    private val ready = UiState(
        page = Page.FILES, granted = true, accessSession = 7L, roots = mapOf(target.root to "手机存储"),
        path = target.path, directoryTarget = target, clipboard = 1, cut = true, clipboardRevision = 17L
    )
    private val replacement = ready.copy(directoryTarget = target.copy(identity = "2:8"))
    private var scene by mutableStateOf(ready)
    private val requests = mutableListOf<Action>()
    private val feedback get() = compose.onNodeWithText("目标文件夹已变化", substring = true)

    private fun launch() {
        compose.setContent { WangFindApp(scene) { requests += it } }
    }

    private fun capture(label: String) = checkNotNull(compose.onNodeWithText(label)
        .assertIsDisplayed().assertIsEnabled().fetchSemanticsNode().config[SemanticsActions.OnClick].action)

    private fun openMove(): () -> Boolean {
        compose.onNodeWithText("粘贴到这里").assertIsDisplayed().performClick()
        compose.onNodeWithText("移动 1 项？").assertIsDisplayed()
        return capture("移动")
    }

    private fun deliver(state: UiState) {
        compose.runOnIdle { scene = state }
        compose.waitForIdle()
    }

    private fun assertRetired(old: () -> Boolean) {
        compose.runOnIdle { old() }
        compose.runOnIdle { assertTrue("a retired dialog submitted $requests", requests.isEmpty()) }
    }

    @Test fun replacingTheMoveDestinationExplainsWhyTheOldConfirmationStopped() {
        launch()
        val old = openMove()
        deliver(replacement)
        compose.onNodeWithText("移动 1 项？").assertDoesNotExist()
        assertRetired(old)
        feedback.assertIsDisplayed()
        deliver(ready)
        compose.onNodeWithText("移动 1 项？").assertDoesNotExist()
        assertRetired(old)
    }

    @Test fun replacingTheOpenNewMenuDestinationCannotLaunchTheOldImport() {
        launch()
        compose.onNodeWithContentDescription("新建或导入").performClick()
        val old = capture("从系统文件选择器导入")
        deliver(replacement)
        compose.onNodeWithText("从系统文件选择器导入").assertDoesNotExist()
        assertRetired(old)
        feedback.assertIsDisplayed()
    }

    @Test fun replacingTheFolderWhileNamingAFileExplainsWhyCreationStopped() {
        launch()
        compose.onNodeWithContentDescription("新建或导入").performClick()
        val create = compose.onNodeWithText("新建文件").assertIsDisplayed()
        val old = if (Build.VERSION.SDK_INT >= 29 && System.getProperty("wfHostScreens") != null) {
            replaceFocusedHostTarget(create)
        } else {
            create.performClick()
            compose.onNode(hasSetTextAction()).performTextInput("original.txt")
            capture("确定").also { deliver(replacement) }
        }
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
        assertRetired(old)
        feedback.assertIsDisplayed()
    }

    @Test fun refreshingTheSameFolderPausesTheMoveWithoutReportingAReplacement() {
        launch()
        openMove()
        deliver(ready.copy(loading = true))
        compose.onNodeWithText("移动").assertIsNotEnabled()
        feedback.assertDoesNotExist()
        deliver(ready.copy(directoryTarget = target.copy(), listingGeneration = 2L))
        feedback.assertDoesNotExist()
        compose.onNodeWithText("移动").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf(Action.Paste(ready)), requests) }
    }

    @Test fun navigationAndANewGrantRetireThePromptWithoutClaimingAReplacement() {
        launch()
        val elsewhere = target.copy(path = "/synthetic/Download/另一目录", identity = "2:9")
        for (next in listOf(
            ready.copy(path = elsewhere.path, directoryTarget = elsewhere),
            replacement.copy(accessSession = ready.accessSession + 1)
        )) {
            val old = openMove()
            deliver(next)
            compose.onNodeWithText("移动 1 项？").assertDoesNotExist()
            feedback.assertDoesNotExist()
            assertRetired(old)
            deliver(ready)
            compose.onNodeWithText("移动 1 项？").assertDoesNotExist()
            feedback.assertDoesNotExist()
        }
    }

    private val right = Overlay(dual = true, alternate = target.path, directoryTarget = target)
    private var pane by mutableStateOf(right)

    private fun launchAlternate() {
        val left = target.copy(path = "/synthetic/source", identity = "2:2")
        scene = ready.copy(path = left.path, directoryTarget = left)
        val entries = listOf(Entry("/synthetic/source/selected.txt", "selected.txt", identity = "2:3"))
        compose.setContent {
            WangFindTheme {
                Column {
                    AlternatePasteControls(scene, pane, propose = { request ->
                        AlternatePaste(request, entries, scene.accessSession).takeIf {
                            it.matches(scene, pane, entries, scene.accessSession)
                        }
                    }, paste = { requests += it.request })
                }
            }
        }
    }

    private fun openAlternateMove(): () -> Boolean {
        compose.onNodeWithText("移动 1 项到此处").assertIsEnabled().performClick()
        compose.onNodeWithText("移动 1 项？").assertIsDisplayed()
        compose.onNodeWithText("selected.txt").assertIsDisplayed()
        return capture("移动")
    }

    @Test fun replacingTheRightPaneDestinationRetiresTheOldMoveAndExplainsWhy() {
        launchAlternate()
        val old = openAlternateMove()
        compose.runOnIdle { pane = right.copy(directoryTarget = replacement.directoryTarget) }
        compose.onNodeWithText("移动 1 项？").assertDoesNotExist()
        assertRetired(old)
        feedback.assertIsDisplayed()
        compose.runOnIdle { pane = right }
        openAlternateMove()
        assertRetired(old)
        compose.onNodeWithText("移动").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf(Action.Paste(scene, target.path, target)), requests) }
    }

    @Test fun rightPaneNavigationAndClipboardChangesDoNotReportAReplacement() {
        launchAlternate()
        val elsewhere = target.copy(path = "/synthetic/other", identity = "2:9")
        val first = openAlternateMove()
        compose.runOnIdle { pane = right.copy(alternate = elsewhere.path, directoryTarget = elsewhere) }
        compose.onNodeWithText("移动 1 项？").assertDoesNotExist()
        assertRetired(first)
        feedback.assertDoesNotExist()
        val second = openAlternateMove()
        deliver(scene.copy(clipboardRevision = scene.clipboardRevision + 1))
        compose.onNodeWithText("移动 1 项？").assertDoesNotExist()
        assertRetired(second)
        feedback.assertDoesNotExist()
    }

    @Test fun rightPaneRefreshPausesOnlyTheExistingMove() {
        launchAlternate()
        openAlternateMove()
        compose.runOnIdle { pane = right.copy(loading = true) }
        compose.onNodeWithText("移动").assertIsNotEnabled()
        feedback.assertDoesNotExist()
        compose.runOnIdle { pane = right }
        feedback.assertDoesNotExist()
        compose.onNodeWithText("移动").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf(Action.Paste(scene, target.path, target)), requests) }
    }

    // A focused Material dialog can continuously remeasure on Robolectric.
    // Drive the placed editor and keep the enabled button before replacing
    // the folder, instead of submitting through editFocusedHostDialog.
    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    private fun replaceFocusedHostTarget(create: SemanticsNodeInteraction): () -> Boolean {
        val clock = compose.mainClock
        fun nodes(): List<SemanticsNode> {
            repeat(4) {
                clock.advanceTimeByFrame()
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            }
            return compose.runOnUiThread {
                val placed = mutableListOf<SemanticsNode>()
                fun visit(node: SemanticsNode) {
                    if (node.layoutInfo.isPlaced && !node.boundsInWindow.isEmpty) placed += node
                    node.children.forEach(::visit)
                }
                fun collect(view: android.view.View) {
                    if (!view.isShown || !view.isAttachedToWindow) return
                    if (view is androidx.compose.ui.platform.ViewRootForTest) visit(view.semanticsOwner.rootSemanticsNode)
                    else if (view is android.view.ViewGroup) repeat(view.childCount) { collect(view.getChildAt(it)) }
                }
                check(Build.VERSION.SDK_INT >= 29) { "The host dialog probe requires WindowInspector" }
                android.view.inspector.WindowInspector.getGlobalWindowViews().forEach(::collect)
                placed
            }
        }
        clock.autoAdvance = false
        try {
            create.performClick()
            clock.advanceTimeBy(320L)
            val field = nodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
            val edit = checkNotNull(field.config[SemanticsActions.SetText].action)
            compose.runOnUiThread { assertTrue(edit(AnnotatedString("original.txt"))) }
            val confirm = nodes().single {
                it.config.getOrNull(SemanticsProperties.Text)?.any { value -> value.text == "确定" } == true &&
                    it.config.getOrNull(SemanticsActions.OnClick) != null
            }
            assertNull(confirm.config.getOrNull(SemanticsProperties.Disabled))
            val submit = checkNotNull(confirm.config[SemanticsActions.OnClick].action)
            compose.runOnUiThread { scene = replacement }
            clock.advanceTimeBy(320L)
            return submit
        } finally {
            clock.autoAdvance = true
        }
    }
}
