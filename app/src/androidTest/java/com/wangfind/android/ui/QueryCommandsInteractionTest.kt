package com.wangfind.android.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangfind.android.index.QueryComposer
import com.wangfind.android.index.QueryField
import com.wangfind.android.model.Action
import com.wangfind.android.model.Page
import com.wangfind.android.model.ThemeMode
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic UI echo with the actual command catalog. Native predicate results have separate DB tests. */
@RunWith(AndroidJUnit4::class)
class QueryCommandsInteractionTest {
    @get:Rule val compose = createComposeRule()
    private var state by mutableStateOf(designData(Page.SEARCH))
    private val events = mutableListOf<Action.Search>()
    private val input get() = compose.onNodeWithContentDescription("搜索文件")

    private fun mount(query: String = "", dark: Boolean = false, viewport: Viewport = Viewport(393, 786)) {
        state = state.copy(query = query, theme = if (dark) ThemeMode.DARK else ThemeMode.LIGHT)
        compose.setContent {
            RenderViewport(viewport) {
                WangFindApp(state) { action ->
                    if (action is Action.Search) {
                        events.add(action)
                        state = state.copy(query = action.query)
                    }
                }
            }
        }
    }

    private fun click(tag: String) = compose.onNodeWithTag(tag).performScrollTo().assertIsDisplayed().performClick()
    private fun capture(label: String, tag: String = "wf-controlled-viewport") {
        if (captureOption("wfCapture") == "true") compose.saveViewport("command-$label", tag)
    }
    private fun expect(query: String) {
        assertEquals(query, input.assertIsDisplayed().fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        compose.runOnIdle { assertEquals(Action.Search(query), events.last()) }
    }

    @Test fun emptyInputShowsEveryCommandWithExampleAndAllItsAliases() {
        mount()
        capture("empty")
        click("wf-commands")
        capture("catalog", "wf-command-sheet")
        for (field in QueryField.entries) {
            val row = compose.onNodeWithTag("wf-command-" + field.name)
            row.assertHasClickAction().assert(hasText(field.description, substring = true))
                .assert(hasText(field.example, substring = true))
            field.aliases.forEach { row.assert(hasText(it, substring = true)) }
        }
        click("wf-command-TYPE")
        QueryComposer.typeOptions.keys.forEach {
            compose.onNodeWithTag("wf-type-$it").assertHasClickAction()
        }
        capture("types", "wf-command-sheet")
        compose.onNodeWithContentDescription("关闭指令").performClick()
        compose.runOnIdle { assertTrue(events.isEmpty()) }
    }

    @Test fun visibleTokensFollowTypedAliasesDirectChoiceAndInPlaceEdits() {
        state = state.copy(items = listOf(state.items.first()))
        mount(dark = true)
        input.performTextReplacement("毕业设计 类型：")
        compose.runOnIdle { state = state.copy(items = emptyList(), loading = true) }
        compose.onNodeWithTag("wf-hint-TYPE").assertIsDisplayed()
        input.assertIsFocused()
        capture("prefix")
        compose.onNode(hasText("文档") and hasAnyAncestor(hasTestTag("wf-predicates"))).performClick()
        expect("毕业设计 type:文档")
        input.performTextReplacement("毕业设计 type:文档 来源:微信")
        compose.runOnIdle { state = state.copy(items = listOf(designData(Page.SEARCH).items.first()), loading = false) }
        expect("毕业设计 type:文档 来源:微信")
        capture("combined")
        compose.onNodeWithTag("wf-predicates").performScrollToIndex(1)
        click("wf-edit-1")
        click("wf-type-图片")
        expect("毕业设计 type:图片 来源:微信")
        compose.onNodeWithTag("wf-predicates").performScrollToIndex(2)
        click("wf-remove-2")
        expect("毕业设计 type:图片")
        input.performTextReplacement("毕业设计")
        compose.onNodeWithTag("wf-predicates").assertDoesNotExist()
    }

    @Test fun prefixedFieldCanUseIndexedChoicesAndKeepAKeywordWhenASecondFieldIsAdded() {
        state = state.copy(sourceLabels = listOf("合成相机"))
        mount("课件")
        input.performTextReplacement("课件 ext:")
        compose.onNode(hasText("pdf") and hasAnyAncestor(hasTestTag("wf-predicates"))).performClick()
        expect("课件 ext:pdf")
        input.performTextReplacement("课件 ext:pdf sou")
        click("wf-hint-SOURCE")
        compose.onNodeWithText("合成相机").performScrollTo().performClick()
        expect("课件 ext:pdf source:合成相机")
        click("wf-commands")
        click("wf-command-FUZZY")
        compose.onNodeWithTag("wf-command-input").performTextReplacement("毕计")
        click("wf-command-apply")
        expect("课件 ext:pdf source:合成相机 ~毕计")
    }

    @Test fun incompleteDatesAreEditableAndCancellingNeverOverwritesTheManualQuery() {
        mount("课程", viewport = Viewport(320, 640, 150))
        input.performTextReplacement("课程 dm:>=")
        capture("small-prefix")
        click("wf-hint-MODIFIED")
        compose.onNodeWithContentDescription("关闭指令").performClick()
        expect("课程 dm:>=")
        click("wf-hint-MODIFIED")
        click("wf-command-today")
        expect("课程 dm:>=今天")
        compose.runOnIdle { assertEquals(2, events.size) }
    }

    @Test fun extensionsUseOneOrConditionAndQuickTypeEditsReplaceThePreviousType() {
        mount("报告 type:文档")
        compose.onNodeWithText("类型").performScrollTo().performClick()
        click("wf-type-图片")
        expect("报告 type:图片")
        input.performTextReplacement("课件")
        click("wf-commands")
        click("wf-command-EXT")
        click("wf-more-ext")
        for (ext in listOf("pdf", "docx")) {
            compose.onNode(hasText(ext) and !hasSetTextAction() and hasAnyAncestor(hasTestTag("wf-command-content")))
                .performScrollTo().performClick().assertIsSelected()
            val expected = if (ext == "pdf") "pdf" else "pdf,docx"
            assertEquals(expected, compose.onNodeWithTag("wf-command-input")
                .fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        }
        click("wf-command-apply")
        expect("课件 ext:pdf,docx")
    }
}
