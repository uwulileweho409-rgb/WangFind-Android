package com.wangfind.android.ui

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangfind.android.model.Entry
import com.wangfind.android.model.MatchHints
import com.wangfind.android.model.Page
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Reproduce the result area measured above the API 31 keyboard, then its
 * restored size. These controlled rows do not exercise a real IME. */
@RunWith(AndroidJUnit4::class)
class ImeResultDeviceTest {
    @get:Rule val compose = createComposeRule()

    private fun visibleLabel(piece: String): TextLayoutResult {
        val node = compose.onNodeWithText(piece, substring = true, useUnmergedTree = true).assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { read -> assertTrue(read(layouts)) }
        val result = layouts.single()
        assertFalse(piece, result.hasVisualOverflow || (0 until result.lineCount).any { result.isLineEllipsized(it) })
        val bounds = node.fetchSemanticsNode().boundsInRoot
        val viewport = compose.onNodeWithTag("ime-results").fetchSemanticsNode().boundsInRoot
        assertEquals(piece, result.size.height.toFloat(), bounds.intersect(viewport).height, 1f)
        return result
    }

    @Test fun landscapeResultRetainsTheWholeParentAndTheMatchWhenSpaceReturns() {
        val parent = "Download/WangFindJourney-4fc280a2"
        val name = "毕业设计-4fc280a2.pdf"
        val time = LocalDate.now().atTime(13, 31).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val entry = Entry(
            path = "/synthetic/$parent/$name", name = name, root = "/synthetic",
            ext = "pdf", kind = "文档", source = "下载", size = 602, added = time, baseline = true,
        )
        val hints = MatchHints(nameRanges = listOf(0..3), reason = "拼音首字母")
        val actions = mutableListOf<String>()
        var keyboard by mutableStateOf(true)
        compose.setContent {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                // Match the physical density where possible. Fit smaller test hosts uniformly.
                val scale = minOf(1f, constraints.maxWidth / 2148f, constraints.maxHeight / 519f)
                val width = if (keyboard) 2148 else 1928
                val height = if (keyboard) 277 else 519
                CompositionLocalProvider(LocalDensity provides Density(2.75f * scale, 1.3f)) {
                    WangFindTheme(dark = true) {
                        Surface(Modifier.requiredSize((width / 2.75f).dp, (height / 2.75f).dp).testTag("ime-results")) {
                            WithNameMeasure {
                                LazyVerticalGrid(GridCells.Fixed(1)) {
                                    item {
                                        FileTile(
                                            entry, Page.SEARCH, grid = false, selection = false, checked = false,
                                            starred = false, picking = false, terms = listOf("bysj"), hints = hints,
                                            focused = false, location = null, shortLandscape = true, compactIme = keyboard,
                                            onTap = { actions += "open" }, onSelect = { actions += "select" },
                                            onMenu = { actions += "menu" }, onLocate = { actions += "locate" },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        for (shown in listOf(true, false)) {
            compose.runOnIdle { keyboard = shown }
            val title = visibleLabel(name).layoutInput.text
            assertEquals(listOf("毕业设计"), title.spanStyles.map { title.text.substring(it.start, it.end) })
            val match = visibleLabel(hints.reason).layoutInput.text.text
            val detail = visibleLabel("602 B").layoutInput.text.text
            assertTrue(detail, detail.contains("下载") && detail.contains("历史"))
            if (shown) assertEquals(detail, match) else assertEquals(hints.reason, match)
            assertEquals(parent, visibleLabel(parent).layoutInput.text.text)
            val locate = compose.onNodeWithContentDescription("定位 $name").assertHasClickAction()
            val menu = compose.onNodeWithContentDescription("$name 的更多操作").assertHasClickAction()
            val view = compose.onNodeWithTag("ime-results").fetchSemanticsNode().boundsInRoot
            val targets = listOf(locate, menu).map { it.fetchSemanticsNode().touchBoundsInRoot.intersect(view) }
            val min = 48f * 2.75f * view.width / (if (shown) 2148 else 1928)
            assertTrue(targets.all { minOf(it.width, it.height) + 1f >= min })
            assertTrue(targets.first().right <= targets.last().left + 1f)
            if (captureOption("wfCapture") == "true") {
                compose.saveViewport(if (shown) "ime-result-open" else "ime-result-restored", "ime-results")
            }
            locate.performTouchInput { click() }
            menu.performTouchInput { click() }
        }
        compose.runOnIdle { assertEquals(listOf("locate", "menu", "locate", "menu"), actions) }
    }
}
