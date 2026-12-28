package com.wangfind.android.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangfind.android.model.Action
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Op
import com.wangfind.android.model.Page
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TrashActionDeviceTest {
    @get:Rule val compose = createComposeRule()
    private val known = Entry("slot-1", "报告.pdf", evidence = "/synthetic/报告.pdf", identity = "slot-1")
    private val old = known.copy(path = "slot-2", identity = "lost", name = "讲义.pdf")
    private val sent = mutableListOf<Action>()
    private val panels = mutableListOf<Panel>()

    private fun render(items: List<Entry>) {
        val state = designData(Page.TRASH).copy(items = items)
        compose.setContent {
            WangFindTheme(state.theme, state.density) {
                Column { ItemMenu(items, state, { sent += it }, { panels += it }) }
            }
        }
    }

    @Test fun unverifiedOrMixedItemsKeepRestoreAndRemovePermanentDelete() {
        val items = listOf(known, old)
        render(items)
        compose.onNodeWithText("永久删除").assertDoesNotExist()
        compose.onNodeWithText("缺少可核验", substring = true).assertIsDisplayed()
        compose.onNodeWithText("还原").performClick()
        compose.runOnIdle {
            assertEquals(listOf(Action.Do(Op.RESTORE, items)), sent)
            assertTrue(panels.isEmpty())
        }
    }

    @Test fun verifiedItemStillRequiresAnExplicitConfirmationBeforeItCanBePurged() {
        val items = listOf(known)
        render(items)
        compose.onNodeWithText("永久删除").assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertTrue(sent.isEmpty())
            assertEquals(listOf(Panel.Remove(items, purge = true)), panels)
        }
    }
}
