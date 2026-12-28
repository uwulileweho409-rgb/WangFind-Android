package com.wangfind.android.ui

import androidx.compose.runtime.*
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangfind.android.model.ListDensity
import com.wangfind.android.model.MatchHints
import com.wangfind.android.model.Page
import com.wangfind.android.model.ThemeMode
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** -e wfMatrix true covers every size. A width such as -e wfMatrix 360 selects one group. */
@RunWith(AndroidJUnit4::class)
class MatrixScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun inspectBothCorePagesAtEachSelectedWidthAndFont() {
        val widths = mapOf(320 to 640, 360 to 720, 393 to 786, 411 to 822, 600 to 960)
        val option = captureOption("wfMatrix")
        val capture = captureOption("wfCapture") == "true"
        assumeTrue("Explicit wfMatrix option required", option != null)
        val selected = widths.filterKeys { option == "true" || option == it.toString() }
        assertTrue("Unknown matrix width", selected.isNotEmpty())
        val home = designData(Page.HOME)
        val files = designData(Page.FILES)
        var size by mutableStateOf(Viewport(320, 640))
        var scene by mutableStateOf(home)
        compose.setContent {
            key(size, scene.page) {
                RenderViewport(size) { WangFindApp(scene) { } }
            }
        }
        val failures = mutableListOf<String>()
        for ((short, long) in selected) {
            for ((w, h) in listOf(short to long, long to short)) {
                for (font in listOf(100, 130, 150, 200)) {
                    for (sample in listOf(home, files)) {
                        val label = "matrix-${sample.page.name.lowercase()}-${w}x${h}-f$font"
                        compose.runOnIdle {
                            scene = sample
                            size = Viewport(w, h, font)
                        }
                        if (capture) compose.saveViewport(label) else compose.waitForIdle()
                        try {
                            if (sample.page == Page.FILES) {
                                compose.onNodeWithContentDescription("浏览选项").assertIsDisplayed()
                            } else {
                                compose.onNodeWithText("望寻").assertIsDisplayed()
                            }
                        } catch (_: AssertionError) {
                            failures.add(label)
                        }
                    }
                }
            }
        }
        if (393 in selected) {
            val mixed = files.items.takeLast(8)
            // Use distinct synthetic paths so testing the 10k-list viewport cannot collide on a lazy key.
            val many = List(10_000) { n ->
                val sample = mixed[n % mixed.size]
                sample.copy(path = "${sample.path}#$n")
            }
            val states = mapOf(
                "permission" to home.copy(granted = false),
                "empty" to files.copy(items = emptyList()),
                "amoled" to files.copy(theme = ThemeMode.AMOLED),
                "settings" to files.copy(page = Page.SETTINGS, theme = ThemeMode.DARK),
                "compact" to files.copy(density = ListDensity.COMPACT),
                "relaxed" to files.copy(density = ListDensity.RELAXED),
                "large" to files.copy(items = many, theme = ThemeMode.DARK),
                "error" to files.copy(
                    roots = mapOf("/synthetic" to "存储卡"), items = emptyList(),
                    error = "存储位置不可用，请重新连接存储卡。",
                ),
                "select" to files.copy(items = mixed, selected = mixed.take(3).map { it.path }.toSet()),
            )
            for ((name, sample) in states) {
                compose.runOnIdle {
                    scene = sample
                    size = Viewport(393, 786, if (name == "large") 150 else 100)
                }
                if (capture) compose.saveViewport("matrix-extra-$name") else compose.waitForIdle()
            }
            val repeated = sameNamedDocuments()
            val external = repeated.items.last().root
            val folder = "/课程/毕业设计/图像与原始材料/按季度归档的实验资料及课程讲义/附件"
            val storage = designUsage().copy(folders = listOf(
                "/synthetic$folder" to (6L shl 30), "$external$folder" to (3L shl 30),
            ))
            val extra = listOf(
                Triple("same-name", Viewport(393, 786), repeated),
                Triple("same-name-large", Viewport(320, 640, 200), repeated),
                Triple("same-name-search", Viewport(393, 786, 150), repeated.copy(
                    page = Page.SEARCH, query = "bysj",
                    hints = repeated.items.associate { file ->
                        file.path to MatchHints(nameRanges = listOf(0..3), reason = "拼音首字母")
                    },
                )),
                Triple("picker-type", Viewport(320, 640, 150), pickerRestrictions()),
                Triple("pending", Viewport(393, 786, 130), files.copy(
                    page = Page.SEARCH, query = "is:pending ext:pdf",
                    items = files.items.filter { it.ext == "pdf" }.map { it.copy(pending = true) },
                )),
                Triple("absent-folder", Viewport(320, 640, 200), files.copy(
                    items = emptyList(), error = "目录不可访问或已移动，请返回上一级。",
                )),
                Triple("volume-folders", Viewport(600, 960), repeated.copy(page = Page.STORAGE, usage = storage)),
                Triple("grid-large", Viewport(393, 786, 145), files.copy(grid = true, theme = ThemeMode.DARK)),
                Triple("storage-large", Viewport(320, 640, 200), files.copy(page = Page.STORAGE, usage = designUsage())),
                Triple("tabs-large", Viewport(320, 640, 200), files.copy(
                    tabs = files.tabs + listOf("/synthetic/A/资料", "/synthetic/B/资料"),
                )),
                Triple("selection-limit", Viewport(320, 640, 200), files.copy(
                    more = true, items = many.take(MAX_SELECTION),
                    selected = many.take(MAX_SELECTION).map { it.path }.toSet(),
                )),
            )
            for ((name, target, sample) in extra) {
                compose.runOnIdle { scene = sample; size = target }
                if (capture) compose.saveViewport("matrix-extra-$name") else compose.waitForIdle()
            }
        }
        assertTrue("Core controls were hidden at $failures", failures.isEmpty())
    }
}
