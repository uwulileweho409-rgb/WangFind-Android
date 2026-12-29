package com.wangfind.android.ui

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangfind.android.storage.InstalledSourceApp
import com.wangfind.android.storage.SourceRule
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Exercise the real manager composable with in-memory rule persistence.
 * No actual installed app, personal preference or file is changed.
 */
@RunWith(AndroidJUnit4::class)
class SourceManagementDeviceTest {
    @get:Rule val compose = createComposeRule()

    @Test fun pickAppAddEditDeleteAndRequestReclassification() {
        val saved = AtomicReference(emptyList<SourceRule>())
        val changes = AtomicInteger()
        val refreshes = AtomicInteger()
        compose.setContent {
            WangFindTheme(false) {
                SourceManagementContent(
                    close = {}, onChanged = { changes.incrementAndGet() },
                    loadRules = { saved.get() },
                    saveRules = { saved.set(it) },
                    discoverApps = { listOf(InstalledSourceApp("示例应用", "com.example.source")) },
                    onRefresh = { refreshes.incrementAndGet() },
                )
            }
        }
        waitTag("source-add")
        compose.onNodeWithTag("source-add").performClick()
        compose.onNodeWithTag("source-pick-app").performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("示例应用").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("示例应用").performClick()
        scrollTo("source-editor", "source-directory")
        compose.onNodeWithTag("source-directory").performTextInput("Download/Example")
        scrollTo("source-editor", "source-icon")
        compose.onNodeWithTag("source-icon").performTextInput("📄")
        scrollTo("source-editor", "source-save")
        compose.onNodeWithTag("source-save").performClick()
        compose.waitUntil(5_000) { saved.get().size == 1 && changes.get() == 1 }
        val rule = saved.get().single()
        assertEquals("示例应用", rule.label)
        assertEquals("com.example.source", rule.packageName)
        assertEquals("Download/Example".lowercase(), rule.directory.lowercase())
        assertEquals("📄", rule.icon)

        scrollTo("source-rules-list", "source-edit-${rule.id}")
        compose.onNodeWithTag("source-edit-${rule.id}").performClick()
        scrollTo("source-editor", "source-label")
        compose.onNodeWithTag("source-label").performTextReplacement("我的应用")
        scrollTo("source-editor", "source-save")
        compose.onNodeWithTag("source-save").performClick()
        compose.waitUntil(5_000) { changes.get() == 2 }
        assertEquals(rule.id, saved.get().single().id)
        assertEquals("我的应用", saved.get().single().label)

        scrollTo("source-rules-list", "source-delete-${rule.id}")
        compose.onNodeWithTag("source-delete-${rule.id}").performClick()
        compose.onNodeWithText("删除规则").performClick()
        compose.waitUntil(5_000) { changes.get() == 3 }
        assertTrue(saved.get().isEmpty())
        scrollTo("source-rules-list", "source-reclassify")
        compose.onNodeWithTag("source-reclassify").performClick()
        assertEquals(3, changes.get())
        assertEquals(1, refreshes.get())
    }

    @Test fun failedLoadCannotOverwriteOldRulesAndEmptyRuleCannotBeSaved() {
        val broken = AtomicBoolean(true)
        val writes = AtomicInteger()
        val old = SourceRule("old", "保留规则", packageName = "com.example.old")
        compose.setContent {
            WangFindTheme(false) {
                SourceManagementContent(
                    close = {}, onChanged = {},
                    loadRules = { if (broken.get()) error("test read failure") else listOf(old) },
                    saveRules = { writes.incrementAndGet() },
                    discoverApps = { emptyList() },
                )
            }
        }
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("重新读取").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("source-add").assertDoesNotExist()
        assertEquals(0, writes.get())
        broken.set(false)
        compose.onNodeWithText("重新读取").performClick()
        waitTag("source-add")
        compose.onNodeWithTag("source-add").performClick()
        scrollTo("source-editor", "source-save")
        compose.onNodeWithTag("source-save").performClick()
        scrollTo("source-editor", "source-validation")
        compose.onNodeWithText("请输入应用来源名称。").assertExists()
        assertEquals(0, writes.get())
    }

    private fun waitTag(tag: String) {
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun scrollTo(list: String, child: String) {
        waitTag(list)
        compose.onNodeWithTag(list).performScrollToNode(hasTestTag(child))
    }
}
