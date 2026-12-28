package com.wangfind.android.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Page
import com.wangfind.android.model.ThemeMode
import com.wangfind.android.model.UiState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** All entries are constructed for this test. No storage scans or permissions are involved. */
@RunWith(AndroidJUnit4::class)
class ScreenTest {
    @get:Rule val compose = createComposeRule()

    private fun snapshot(label: String) {
        if (captureOption("wfCapture") == "true") compose.saveViewport(label, "ui-viewport")
    }

    @Test fun renderSyntheticHomeFilesSearchStorageDarkAndWideLayouts() {
        val now = System.currentTimeMillis()
        val root = "/synthetic"
        val demo = listOf(
            Triple("毕业设计 · 终稿.pdf", "文档", "微信"),
            Triple("概率论与数理统计.pdf", "文档", "下载"),
            Triple("十二月课程资料.zip", "压缩包", "QQ"),
            Triple("毕业设计答辩.pptx", "文档", "浏览器"),
            Triple("展览照片.jpg", "图片", "蓝牙"),
            Triple("课程录音.m4a", "音频", "未知"),
            Triple("项目预算.xlsx", "文档", "邮件"),
        ).mapIndexed { index, (name, kind, source) ->
            Entry(
                "$root/Download/$name", name, size = 1357900L * (index + 1), ext = name.substringAfterLast('.'),
                kind = kind, source = source, modified = now - (index + 1L) * 3600000L,
                seen = now - (index + 1L) * 900000L, root = root,
            )
        }
        val home = UiState(
            granted = true, theme = ThemeMode.LIGHT,
            roots = mapOf(root to "手机存储"), path = "$root/Download",
            items = demo, favorites = listOf(demo.first().path),
            tabs = listOf("$root/Download", "$root/Documents"),
            usage = designUsage(root),
        )
        var scene by mutableStateOf(home)
        var wide by mutableStateOf(false)
        var scale by mutableStateOf(1f)
        compose.setContent {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val current = LocalDensity.current
                // Simulate a landscape layout in the same test activity; this is not a device rotation.
                val d = if (wide) {
                    minOf(constraints.maxWidth / 740f, constraints.maxHeight / 350f)
                } else current.density
                CompositionLocalProvider(LocalDensity provides Density(d, scale)) {
                    val area = if (wide) Modifier.requiredSize(740.dp, 350.dp) else Modifier.fillMaxSize()
                    Box(area.testTag("ui-viewport")) { WangFindApp(scene) { } }
                }
            }
        }
        compose.onNodeWithText("望寻").assertIsDisplayed()
        snapshot("home")
        compose.runOnIdle { scene = home.copy(page = Page.FILES) }
        compose.onNodeWithContentDescription("浏览选项").assertIsDisplayed()
        snapshot("files")
        compose.runOnIdle {
            scene = home.copy(page = Page.SEARCH, query = "毕业设计", items = listOf(demo[0], demo[3]))
        }
        compose.onNodeWithContentDescription("搜索文件").assertIsDisplayed()
        snapshot("search")
        compose.runOnIdle { scene = home.copy(page = Page.STORAGE) }
        compose.onNodeWithText("大文件").assertIsDisplayed()
        compose.onNodeWithText("磁盘已用 87 GB").assertIsDisplayed()
        compose.onNodeWithText("已索引合计 40 GB", substring = true).assertIsDisplayed()
        snapshot("storage")
        compose.runOnIdle {
            scale = 1.45f
            scene = home.copy(page = Page.FILES, grid = true, theme = ThemeMode.DARK)
        }
        compose.onNodeWithContentDescription("新建或导入").assertIsDisplayed()
        snapshot("files-dark-large")
        compose.runOnIdle {
            scale = 1f
            wide = true
            scene = home.copy(page = Page.FILES, theme = ThemeMode.DARK)
        }
        compose.onNodeWithContentDescription("浏览选项").assertIsDisplayed()
        snapshot("files-wide-simulated")
    }
}
