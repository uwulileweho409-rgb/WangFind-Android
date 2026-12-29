package com.wangfind.android.index

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.model.Sort
import com.wangfind.android.preview.Format
import com.wangfind.android.preview.formatFor
import com.wangfind.android.storage.FileFacts
import com.wangfind.android.storage.MediaHint
import com.wangfind.android.ui.canPreview
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** Synthetic index rows only. Do not open, install, or dispatch their contents. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class Dev14CategoryRoutingTest {
    private val root = "/wf-qa/categories"
    private fun entry(name: String, mime: String? = null) = FileFacts.entry(
        File(root, name), root, false, 0L, 1000L, "", 2000L, MediaHint(mime = mime)
    )

    @Test fun appAndVideoRoutesDoNotClaimNativePlaybackOrPackageInstallation() {
        for (name in listOf("录像.MP4", "动画.mkv", "测试.webm")) {
            val movie = entry(name, if (name.endsWith("MP4")) "video/mp4" else null)
            assertEquals("视频", movie.kind)
            assertEquals(Format.UNSUPPORTED, formatFor(name, movie.mime))
            assertFalse(movie.canPreview())
        }
        val app = entry("应用.APK")
        assertEquals("application/vnd.android.package-archive", app.mime)
        for (name in listOf(app.name, "分包.apks", "游戏.XAPK", "示例.aab")) {
            val row = entry(name)
            assertEquals("应用", row.kind)
            assertEquals(Format.ARCHIVE, formatFor(name, row.mime))
            assertTrue(row.canPreview())
            assertFalse(row.copy(pending = true).canPreview())
        }
    }

    @Test fun categoryChipsAndTypeSyntaxReturnTheSameRowsAcrossFormats() = runBlocking<Unit> {
        val groups = listOf(
            Triple("图片", "image", listOf("样例.JPG", "相册.png")),
            Triple("视频", "video", listOf("录像.MP4", "动画.mkv")),
            Triple("音频", "audio", listOf("音轨.flac", "音乐.mp3")),
            Triple("文档", "doc", listOf("表格.xlsx", "演示.pptx", "报告.docx", "阅读.PDF", "笔记.txt")),
            Triple("应用", "apk", listOf("应用.APK", "分包.apks", "游戏.XAPK", "示例.aab")),
            Triple("压缩包", "archive", listOf("样本.zip", "打包.7Z")),
            Triple("其他", "other", listOf("自定义 # % _.wfunknown"))
        )
        val app = ApplicationProvider.getApplicationContext<Application>()
        val database = "wf-category-${UUID.randomUUID()}.db"
        val index = FileIndex(app, database)
        try {
            index.setRoots(setOf(root))
            val batch = index.begin(root, true)
            index.upsert(batch, groups.flatMap { (_, _, names) -> names.map { entry(it) } })
            index.finish(batch, true)
            for ((kind, type, expected) in groups) {
                val filter = index.search("", Sort.NAME, 50, kind = kind)
                assertEquals(kind, expected.sorted(), filter.map { it.name }.sorted())
                assertEquals(type, filter.map { it.path }, index.search("type:$type", Sort.NAME, 50).map { it.path })
            }
            assertEquals("应用.APK", index.search("ext:apk", Sort.NAME, 50).single().name)
        } finally {
            index.close()
            app.deleteDatabase(database)
        }
    }
}
