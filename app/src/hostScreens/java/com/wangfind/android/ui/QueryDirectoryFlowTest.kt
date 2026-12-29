package com.wangfind.android.ui

import android.app.AppOpsManager
import android.os.Environment
import android.os.Process
import android.os.storage.StorageManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangfind.android.WangFind
import com.wangfind.android.model.Action
import com.wangfind.android.model.Page
import com.wangfind.android.model.UiState
import com.wangfind.android.storage.Volumes
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowEnvironment
import org.robolectric.shadows.StorageVolumeBuilder

/** Real Compose controls, a synthetic mounted volume, and an immediate echo of each search request. */
@Config(sdk = [31], application = WangFind::class, qualifiers = "zh-rCN-w393dp-h751dp-port-xhdpi")
@RunWith(AndroidJUnit4::class)
class QueryDirectoryFlowTest {
    @get:Rule val temp = TemporaryFolder()
    @get:Rule val compose = createComposeRule()
    private val app get() = ApplicationProvider.getApplicationContext<WangFind>()
    private lateinit var download: File
    private val requests = CopyOnWriteArrayList<Action.Search>()
    private val expected = mutableListOf<Action.Search>()
    private val field get() = compose.onNodeWithContentDescription("搜索文件")

    @Before fun mountAndDisplay() {
        val root = temp.newFolder("volume").canonicalFile
        download = File(root, "Download").apply { check(mkdir()) }
        check(File(download, "课程资料").mkdir())
        ShadowEnvironment.addExternalDir(root.path)
        val storage = shadowOf(requireNotNull(app.getSystemService(StorageManager::class.java)))
        storage.resetStorageVolumeList()
        storage.addStorageVolume(StorageVolumeBuilder(
            "primary", root, "Synthetic", Process.myUserHandle(), Environment.MEDIA_MOUNTED
        ).setIsPrimary(true).build())
        shadowOf(requireNotNull(app.getSystemService(AppOpsManager::class.java))).setMode(
            "android:manage_external_storage", app.applicationInfo.uid, app.packageName, AppOpsManager.MODE_ALLOWED
        )
        assertEquals(root, Volumes.list(app).single().dir)
        var state by mutableStateOf(UiState(
            granted = true, page = Page.SEARCH, path = root.path,
            roots = mapOf(root.path to "内部存储")
        ))
        compose.setContent {
            WangFindApp(state) { action ->
                if (action is Action.Search) {
                    requests.add(action)
                    state = state.copy(query = action.query)
                }
            }
        }
        assertField("")
        compose.onNodeWithTag("wf-predicates").assertDoesNotExist()
    }

    @After fun shutdown() = runBlocking {
        app.processScope.coroutineContext.job.cancelAndJoin()
    }

    private fun assertField(text: String) {
        val input = field.assertIsDisplayed().fetchSemanticsNode()
        assertEquals(text, input.config[SemanticsProperties.EditableText].text)
    }

    private fun expect(text: String, clearFilters: Boolean = false) {
        expected += Action.Search(text, clearFilters)
        // Directory listing and the final permission check both run off the UI thread.
        compose.waitUntil(10_000) { requests.size >= expected.size }
        assertField(text)
        assertEquals(expected, requests.toList())
    }

    private fun click(tag: String) {
        val node = compose.onNodeWithTag(tag)
        if (!node.isDisplayed()) node.performScrollTo()
        node.assertIsDisplayed().assertIsEnabled().assertHasClickAction().performClick()
    }

    private fun command(name: String) {
        click("wf-commands")
        click("wf-command-$name")
    }

    private fun waitForRow(label: String) {
        // The tag is reused at each depth. Require the new label before taking the next step.
        val row = hasTestTag("wf-path-row-0") and (hasText(label) or hasAnyDescendant(hasText(label)))
        compose.waitUntil(10_000) { compose.onAllNodes(row).fetchSemanticsNodes().size == 1 }
        compose.onNode(row).performScrollTo().assertIsDisplayed()
    }

    private fun remove(index: Int) {
        compose.onNodeWithTag("wf-predicates").performScrollToIndex(index)
        click("wf-remove-$index")
    }

    @Test fun selectDownloadDocumentsTodayRemoveEachConditionAndClearWithoutTyping() {
        command("PATH")
        waitForRow("内部存储")
        click("wf-path-row-0")
        waitForRow("Download")
        click("wf-path-row-0")
        waitForRow("课程资料")
        click("wf-path-select")
        val absolute = download.path + "/"
        val path = if (absolute.any(Char::isWhitespace)) "path:\"$absolute\"" else "path:$absolute"
        expect(path)

        command("TYPE")
        click("wf-type-文档")
        expect("$path type:文档")
        command("DATE")
        click("wf-command-today")
        expect("$path type:文档 date:今天")

        // Remove each predicate in turn while holding the other two fixed.
        remove(2)
        expect("$path type:文档")
        command("DATE")
        click("wf-command-today")
        expect("$path type:文档 date:今天")
        remove(1)
        expect("$path date:今天")
        command("TYPE")
        click("wf-type-文档")
        expect("$path date:今天 type:文档")
        remove(0)
        expect("date:今天 type:文档")

        compose.onNodeWithContentDescription("清空所有条件和关键词").assertIsDisplayed().performClick()
        expect("", clearFilters = true)
        compose.onNodeWithTag("wf-predicates").assertDoesNotExist()
        compose.onNodeWithTag("wf-commands").assertIsDisplayed()
    }
}
