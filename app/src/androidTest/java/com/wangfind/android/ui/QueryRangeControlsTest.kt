package com.wangfind.android.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangfind.android.index.QueryComposer
import com.wangfind.android.index.QueryField
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class QueryRangeControlsTest {
    @get:Rule val compose = createComposeRule()
    private val applied = mutableListOf<String?>()

    private fun launch(field: QueryField, initial: String, font: Int = 100) {
        compose.setContent {
            RenderViewport(Viewport(264, 560, font)) {
                WangFindTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        QueryRangeControls(
                            field, initial,
                            applyValue = { applied += QueryComposer.put("论文", field, it) },
                            applyRange = { lo, hi -> applied += QueryComposer.putRange("论文", field, lo, hi) },
                        )
                    }
                }
            }
        }
    }

    private fun apply() {
        compose.onNodeWithTag("wf-command-apply-range").performScrollTo().assertIsDisplayed().performClick()
    }

    @Test fun todayWorksInOneTapWithLargeType() {
        launch(QueryField.DATE, "", font = 200)
        compose.onNodeWithTag("wf-command-today").assertTextEquals("今天").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals("论文 date:今天", applied.single()) }
    }

    @Test fun modifyingMinutePreservesComparisonAndAllowsExplicitWholeDay() {
        launch(QueryField.MODIFIED, "<=2026-01-02T09:05")
        compose.onNodeWithText("09:05").performScrollTo().assertIsDisplayed()
        apply()
        compose.onNodeWithText("改为全天").performScrollTo().performClick()
        apply()
        compose.runOnIdle {
            assertEquals(listOf("论文 dm:<=2026-01-02T09:05", "论文 dm:<=2026-01-02"), applied)
        }
    }

    @Test fun rangeHasIndependentUnitsAndPreservesDecimalLowerBoundAcrossModeChange() {
        launch(QueryField.SIZE, ">=1.5KiB")
        compose.onNodeWithText("区间").performScrollTo().performClick()
        val fields = compose.onAllNodes(hasSetTextAction()).assertCountEquals(2)
        fields[1].performScrollTo().performTextInput("20")
        apply()
        compose.runOnIdle {
            assertEquals("论文 size:>=1.5KB size:<=20MB", applied.single())
        }
    }

    @Test fun sizeShortcutMatchesSearchForLargeAttachments() {
        launch(QueryField.SIZE, "")
        compose.onNodeWithText("大于 100 MB").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals("论文 size:>100MB", applied.single()) }
    }
}
