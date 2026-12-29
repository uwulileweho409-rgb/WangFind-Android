package com.wangfind.android.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangfind.android.model.MatchHints
import com.wangfind.android.model.Page
import com.wangfind.android.model.UiState
import java.util.Locale
import kotlin.math.min
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Check touch geometry against the controlled composition, including the actual local density.
 * These are semantic and reachability checks. They do not emulate TalkBack or the physical IME.
 */
@RunWith(AndroidJUnit4::class)
class AccessibilityScreenTest {
    @get:Rule val compose = createComposeRule()

    private data class Scene(val name: String, val state: UiState)
    private val issues = mutableListOf<String>()
    private var checks = 0
    private var minimum = Float.POSITIVE_INFINITY

    private fun evidence(id: String, condition: Boolean, message: String) {
        checks++
        if (!condition) issues.add("$id $message")
    }

    private fun inspect(id: String, block: () -> Unit) {
        try {
            block()
        } catch (failure: AssertionError) {
            val first = failure.message?.lineSequence()?.firstOrNull()?.take(140).orEmpty()
            issues.add("$id $first")
        }
    }

    private fun targets(
        id: String,
        size: Viewport,
        actions: List<Pair<String, SemanticsMatcher>>,
        scroll: Boolean = false,
    ) {
        val viewport = compose.onNodeWithTag("wf-controlled-viewport").fetchSemanticsNode().boundsInRoot
        val scale = viewport.width / size.width
        check(scale.isFinite() && scale > 0f)
        val seen = mutableListOf<Pair<String, Rect>>()
        for ((name, matcher) in actions) {
            val label = "$id/$name"
            inspect(label) {
                val item = compose.onNode(matcher)
                if (scroll) item.performScrollTo()
                val node = item.assertIsDisplayed().assertIsEnabled().assertHasClickAction().fetchSemanticsNode()
                val config = node.config
                val spoken = config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it.isNotBlank() } ||
                    config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.isNotBlank() }
                evidence(label, spoken, "missing an accessible name")
                val area = node.touchBoundsInRoot
                val width = min(area.right, viewport.right) - maxOf(area.left, viewport.left)
                val height = min(area.bottom, viewport.bottom) - maxOf(area.top, viewport.top)
                val edge = min(width, height) / scale
                minimum = min(minimum, edge)
                // One physical pixel permits integer rounding when mapping dp to a bounded display.
                evidence(label, min(width, height) + 1f >= 48f * scale,
                    "visible touch target ${dp(width / scale)}x${dp(height / scale)}dp")
                val visual = node.boundsInRoot
                evidence(label,
                    visual.left >= viewport.left - 1 && visual.top >= viewport.top - 1 &&
                        visual.right <= viewport.right + 1 && visual.bottom <= viewport.bottom + 1,
                    "visual bounds escape the viewport")
                if (!scroll) {
                    for ((other, previous) in seen) {
                        val x = min(area.right, previous.right) - maxOf(area.left, previous.left)
                        val y = min(area.bottom, previous.bottom) - maxOf(area.top, previous.top)
                        evidence(label, x <= 1f || y <= 1f, "overlaps adjacent target $other")
                    }
                    seen.add(name to area)
                }
            }
        }
    }

    private fun dp(number: Float) = String.format(Locale.ROOT, "%.1f", number)

    private fun textItems(vararg labels: String) = labels.map { it to hasText(it) }

    private fun icons(vararg labels: String) = labels.map { it to hasContentDescription(it) }

    private fun checkScene(id: String, scene: Scene, size: Viewport) {
        val file = scene.state.items.firstOrNull()
        when (scene.name) {
            "permission" -> {
                inspect(id) { compose.onNodeWithText(checkNotNull(file).name).assertDoesNotExist() }
                targets(id, size, textItems("授权访问文件", "暂不授权"), scroll = true)
            }
            "search" -> {
                targets(id, size, icons("返回", "搜索文件", "清空关键词", "筛选条件"))
                inspect(id) {
                    val input = compose.onNodeWithContentDescription("搜索文件").fetchSemanticsNode()
                    evidence(id, input.config.getOrNull(SemanticsActions.SetText) != null, "search input cannot be edited")
                    evidence(id, input.config.getOrNull(SemanticsProperties.EditableText)?.text == "bysj",
                        "search text differs from the displayed query")
                    val item = checkNotNull(file)
                    compose.onNodeWithTag("wangfind-content").performScrollToNode(hasText(item.name))
                    val row = compose.onNodeWithText(item.name).assertIsDisplayed().fetchSemanticsNode()
                    evidence(id, row.config.getOrNull(SemanticsActions.OnLongClick)?.label == "选择项目",
                        "missing selection action label")
                    evidence(id, row.config.getOrNull(SemanticsActions.OnClick)?.label == "打开文件",
                        "missing open action label")
                    targets(id, size, icons("定位 ${item.name}", "${item.name} 的更多操作"))
                }
            }
            "select" -> {
                targets(id, size, icons("取消选择") + textItems("全选", "反选"))
                targets(id, size, textItems("复制", "剪切", "分享", "删除", "更多"))
                inspect(id) {
                    compose.onNodeWithText("已选 1 项").assertIsDisplayed()
                    val item = checkNotNull(file)
                    compose.onNodeWithTag("wangfind-content").performScrollToNode(hasText(item.name))
                    compose.onNodeWithText(item.name).assertIsDisplayed().assertIsSelected()
                }
            }
            "error" -> {
                inspect(id) {
                    compose.onNodeWithTag("wangfind-content").performScrollToNode(hasText("重试"))
                    compose.onNodeWithText("存储位置不可用，请重新连接存储卡。").assertIsDisplayed()
                    targets(id, size, textItems("重试"))
                }
            }
        }
    }

    @Test fun coreActionsRemainNamedOperableAndReachableAtDynamicFontSizes() {
        val base = designData(Page.FILES)
        val pdf = base.items.first { !it.dir }
        val files = base.copy(items = listOf(pdf), tabs = listOf(base.path))
        val scenes = listOf(
            Scene("permission", files.copy(granted = false)),
            Scene("search", files.copy(
                page = Page.SEARCH, query = "bysj",
                hints = mapOf(pdf.path to MatchHints(nameRanges = listOf(0..3), reason = "拼音首字母")),
            )),
            Scene("select", files.copy(selected = setOf(pdf.path))),
            Scene("error", files.copy(
                roots = mapOf("/synthetic" to "存储卡"), items = emptyList(),
                error = "存储位置不可用，请重新连接存储卡。", retryTicketId = 41L,
            )),
        )
        val matrix = captureOption("wfMatrix")
        val capture = captureOption("wfCapture") == "true"
        val widths = mapOf(320 to 640, 360 to 720, 393 to 786, 411 to 822, 600 to 960)
        val viewports = if (matrix == null) listOf(Viewport(393, 786)) else buildList {
            for ((w, h) in widths) {
                if (matrix != "true" && matrix != w.toString()) continue
                for (scale in listOf(100, 130, 150, 200)) add(Viewport(w, h, scale))
            }
        }
        check(viewports.isNotEmpty())
        var viewport by mutableStateOf(viewports.first())
        var sample by mutableStateOf(scenes.first())
        compose.setContent {
            key(viewport, sample.name) {
                RenderViewport(viewport) { WangFindApp(sample.state) {} }
            }
        }
        var issueScreens = 0
        for (size in viewports) for (scene in scenes) {
            val id = "a11y-${scene.name}-${size.width}x${size.height}-f${size.fontPercent}"
            compose.runOnIdle { viewport = size; sample = scene }
            compose.waitForIdle()
            if (capture && scene.name == "permission" && size.width == 320 && size.fontPercent == 200) {
                compose.saveViewport("matrix-extra-$id-initial")
            }
            val before = issues.size
            checkScene(id, scene, size)
            val diagnostic = issues.size > before
            val sampleScreen = (size.width == 393 && size.fontPercent == 100) ||
                (size.width == 320 && size.fontPercent == 200)
            if (capture && (sampleScreen || diagnostic && issueScreens < 12)) {
                compose.saveViewport("matrix-extra-$id")
                if (diagnostic) issueScreens++
            }
            println("WF_A11Y $id issues=${issues.size - before}")
        }
        println("WF_A11Y checks=$checks failures=${issues.size} minimumDp=${dp(minimum)}")
        issues.forEach { println("WF_A11Y_FAILURE $it") }
        assertTrue(issues.joinToString("\n"), issues.isEmpty())
    }
}
