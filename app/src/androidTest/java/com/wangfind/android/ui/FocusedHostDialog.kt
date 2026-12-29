package com.wangfind.android.ui

import android.os.Build
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import org.junit.Assert.*

// Robolectric can continuously remeasure a focused Material dialog. Drive bounded
// frames and the real, placed editor and button while the Compose clock is paused.
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
internal fun ComposeContentTestRule.editFocusedHostDialog(
    initial: String, newName: String, setRefreshing: ((Boolean) -> Unit)? = null
) {
    fun visibleNodes(): List<SemanticsNode> {
        repeat(4) {
            mainClock.advanceTimeByFrame()
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        }
        return runOnUiThread {
            val result = mutableListOf<SemanticsNode>()
            fun visit(node: SemanticsNode) {
                if (node.layoutInfo.isPlaced && !node.boundsInWindow.isEmpty) result.add(node)
                node.children.forEach(::visit)
            }
            fun collect(view: android.view.View) {
                if (!view.isShown || !view.isAttachedToWindow) return
                if (view is androidx.compose.ui.platform.ViewRootForTest) visit(view.semanticsOwner.rootSemanticsNode)
                else if (view is android.view.ViewGroup) repeat(view.childCount) { collect(view.getChildAt(it)) }
            }
            if (Build.VERSION.SDK_INT >= 29) {
                android.view.inspector.WindowInspector.getGlobalWindowViews().forEach(::collect)
            }
            result
        }
    }
    val editor = visibleNodes().single {
        it.config.getOrNull(SemanticsProperties.EditableText)?.text == initial &&
            it.config.getOrNull(SemanticsActions.SetText) != null
    }
    assertEquals(true, editor.config.getOrNull(SemanticsProperties.Focused))
    runOnUiThread {
        val set = checkNotNull(editor.config[SemanticsActions.SetText].action)
        assertTrue(set(androidx.compose.ui.text.AnnotatedString(newName)))
    }
    fun checkForm(enabled: Boolean): SemanticsNode {
        val edited = visibleNodes()
        assertTrue(edited.any { it.config.getOrNull(SemanticsProperties.EditableText)?.text == newName })
        val confirm = edited.single {
            it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "确定" } == true &&
                it.config.getOrNull(SemanticsActions.OnClick) != null
        }
        if (enabled) assertNull(confirm.config.getOrNull(SemanticsProperties.Disabled))
        else assertNotNull(confirm.config.getOrNull(SemanticsProperties.Disabled))
        return confirm
    }
    var confirm = checkForm(enabled = true)
    if (setRefreshing != null) {
        runOnUiThread { setRefreshing(true) }
        checkForm(enabled = false)
        runOnUiThread { setRefreshing(false) }
        confirm = checkForm(enabled = true)
    }
    runOnUiThread { assertTrue(checkNotNull(confirm.config[SemanticsActions.OnClick].action)()) }
}
