package com.wangfind.android.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangfind.android.model.MatchHints
import com.wangfind.android.model.Page
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SearchEvidenceDeviceTest {
    @get:Rule val compose = createComposeRule()

    private fun label(piece: String): AnnotatedString {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(piece, substring = true, useUnmergedTree = true).assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { read -> assertTrue(read(layouts)) }
        return layouts.single().layoutInput.text
    }

    @Test fun searchMarksOnlyPinyinAndSelectedSourceWithoutHighlightingSizeUnits() {
        val start = designData(Page.HOME)
        val row = start.items.first().copy(
            path = "/synthetic/Download/毕业设计.pdf", name = "毕业设计.pdf", root = "/synthetic",
            size = 1_363_148, source = "微信", modified = 0, added = 0, seen = 0,
        )
        var hints by mutableStateOf(MatchHints(nameRanges = listOf(0..3), reason = "拼音首字母"))
        compose.setContent {
            RenderViewport(Viewport(393, 786)) {
                val query = if (hints.sourceMatched) "bysj source:微信" else "b"
                WangFindApp(start.copy(
                    page = Page.SEARCH, query = query, items = listOf(row), hints = mapOf(row.path to hints),
                )) {}
            }
        }
        val name = label("毕业设计.pdf")
        assertTrue(name.spanStyles.any { it.start == 0 && it.end == 4 })
        assertTrue(label("1.3 MB").spanStyles.isEmpty())
        compose.runOnIdle { hints = hints.copy(sourceMatched = true) }
        val marked = label("1.3 MB")
        assertEquals(listOf("微信"), marked.spanStyles.map { marked.text.substring(it.start, it.end) })
        if (captureOption("wfCapture") == "true") compose.saveViewport("search-mixed-source")
    }
}
