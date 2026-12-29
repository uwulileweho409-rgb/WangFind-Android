package com.wangfind.android.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Page
import com.wangfind.android.model.ThemeMode
import com.wangfind.android.model.UiState
import com.wangfind.android.model.Usage
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt
import org.junit.Assert.assertTrue

/** Controlled composition size. Does not change the device configuration or fake a physical rotation. */
internal data class Viewport(val width: Int, val height: Int, val fontPercent: Int = 100)

@Composable
internal fun RenderViewport(size: Viewport, content: @Composable () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val density = minOf(
            constraints.maxWidth / size.width.toFloat(),
            constraints.maxHeight / size.height.toFloat(),
        )
        CompositionLocalProvider(LocalDensity provides Density(density, size.fontPercent / 100f)) {
            Box(Modifier.requiredSize(size.width.dp, size.height.dp).testTag("wf-controlled-viewport")) {
                content()
            }
        }
    }
}

private val hostOutput: String?
    get() = System.getProperty("wfHostScreens")?.takeIf { it.isNotBlank() && File(it).isAbsolute }

internal fun captureOption(key: String): String? =
    if (hostOutput == null) InstrumentationRegistry.getArguments().getString(key)
    else System.getProperty(key)

/** Draw the window that owns the requested node in an explicitly opted-in native Robolectric run.
 * On a device, the Compose test framework obtains the actual pixels via captureToImage.
 */
internal fun ComposeContentTestRule.pixelsOf(node: SemanticsNodeInteraction) =
    if (hostOutput == null) node.captureToImage() else hostBitmap(node).asImageBitmap()

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
private fun ComposeContentTestRule.hostBitmap(node: SemanticsNodeInteraction): Bitmap {
    val semantics = node.fetchSemanticsNode()
    val rect = semantics.boundsInWindow
    return runOnUiThread {
        // Compose sheets live in their own window. Drawing the Activity at these coordinates
        // would silently photograph unrelated results behind the sheet.
        val view = (semantics.root as androidx.compose.ui.platform.ViewRootForTest).view.rootView
        check(view.isAttachedToWindow && view.isShown)
        val origin = IntArray(2)
        view.getLocationInWindow(origin)
        val width = rect.width.roundToInt()
        val height = rect.height.roundToInt()
        check(width > 0 && height > 0) { "The requested viewport has no measured area" }
        val image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        canvas.translate(origin[0] - rect.left, origin[1] - rect.top)
        view.draw(canvas)
        image
    }
}

internal fun ComposeContentTestRule.saveViewport(label: String, tag: String = "wf-controlled-viewport") {
    waitForIdle()
    check(label.matches(Regex("[a-z0-9-]+")))
    val host = hostOutput
    val bitmap = pixelsOf(onNodeWithTag(tag)).asAndroidBitmap()
    val output = if (host == null) {
        File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "screens")
    } else File(host)
    assertTrue(output.isDirectory || output.mkdirs())
    val image = File(output, "$label.png")
    image.outputStream().buffered().use {
        assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
    }
    assertTrue(image.length() > 128L)
    val probe = if (bitmap.config == Bitmap.Config.HARDWARE) {
        requireNotNull(bitmap.copy(Bitmap.Config.ARGB_8888, false))
    } else bitmap
    val colors = hashSetOf<Int>()
    for (y in 0 until bitmap.height step (bitmap.height / 96).coerceAtLeast(1)) {
        for (x in 0 until bitmap.width step (bitmap.width / 96).coerceAtLeast(1)) {
            val pixel = probe.getPixel(x, y)
            if (Color.alpha(pixel) > 0) colors.add(pixel)
        }
    }
    assertTrue("Flat or empty screenshot: $label", colors.size >= 3)
    val renderer = if (host == null) "device" else "robolectric-native"
    println("WF_SCREEN $label ${bitmap.width}x${bitmap.height} $renderer")
}

internal fun designUsage(root: String = "/synthetic") = Usage(
    total = 128L shl 30, free = 41L shl 30, count = 13867,
    kinds = mapOf("视频" to (24L shl 30), "图片" to (10L shl 30), "文档" to (6L shl 30)),
    folders = listOf("$root/DCIM" to (26L shl 30), "$root/Download" to (8L shl 30)),
)

internal fun designData(page: Page): UiState {
    val root = "/synthetic"
    val path = "$root/Download"
    val clock = LocalDate.now().atTime(16, 47).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    val rows = listOf(
        Triple("毕业设计 · 答辩终稿.pdf", "文档", "微信"),
        Triple("概率论与数理统计（第 4 版）.pdf", "文档", "下载"),
        Triple("十二月课程资料.zip", "压缩包", "QQ"),
        Triple("展览现场 03.jpg", "图片", "蓝牙"),
        Triple("实验报告与演示文稿.pptx", "文档", "浏览器"),
        Triple("英语听力练习.m4a", "音频", "未知"),
        Triple("项目结算 · Revised 预算表.xlsx", "文档", "邮件"),
        Triple("课程附件（校对版）.docx", "文档", "微信"),
        Triple("开源工具安装包.apk", "应用", "下载"),
        Triple("武汉实习记录 05.mp4", "视频", "QQ"),
        Triple("毕业设计研究资料汇编（含用户研究、竞品对比、功能实现、迭代与最终答辩材料）修订终稿.pdf", "文档", "下载"),
        Triple("2026_very_long_unbroken_filename_for_looking_at_suffix_preservation_revision_019.docx", "文档", "邮件"),
        Triple("100% + [草稿] #2（含附录）.txt", "文档", "未知"),
        Triple("Photos · 归档合集.zip", "压缩包", "下载"),
        Triple("Research ‘A’ — 2026.pdf", "文档", "ChatGPT"),
        Triple("山海与城市.png", "图片", "蓝牙"),
    )
    val files = rows.mapIndexed { index, (name, kind, source) ->
        val time = clock - index * 1_860_000L
        Entry(
            path = "$path/$name", name = name, size = 1_332_410L * (index + 1),
            modified = time, added = time, seen = time, root = root, ext = name.substringAfterLast('.'),
            kind = kind, source = source, mime = if (name.endsWith(".pdf")) "application/pdf" else "",
        )
    }
    val folders = listOf("毕业设计", "项目归档").mapIndexed { index, name ->
        Entry("$path/$name", name, dir = true, kind = "文件夹", modified = clock - index * 3600000, root = root)
    }
    return UiState(
        page = page, granted = true, theme = ThemeMode.LIGHT,
        roots = mapOf(root to "内部存储"), path = path, tabs = listOf(path, "$root/Documents"),
        items = if (page == Page.FILES) folders + files else files, favorites = listOf(files.first().path),
    )
}

internal fun sameNamedDocuments(): UiState {
    val home = designData(Page.HOME)
    val first = home.items.first()
    val second = home.items[1].copy(
        root = "/sd-card", path = "/sd-card/Download/${first.name}", name = first.name, source = "QQ",
    )
    return home.copy(
        roots = home.roots + (second.root to "存储卡"),
        items = listOf(first, second),
    )
}

internal fun pickerRestrictions(): UiState {
    val home = designData(Page.HOME)
    return home.copy(
        page = Page.FILES, picking = true, canPickMany = true,
        items = listOf(
            home.items[0], home.items[2].copy(pending = true, incompatible = true),
            home.items[1].copy(pending = true),
        ),
    )
}
