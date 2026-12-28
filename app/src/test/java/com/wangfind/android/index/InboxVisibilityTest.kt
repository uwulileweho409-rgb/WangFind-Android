package com.wangfind.android.index

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Sort
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class InboxVisibilityTest {
    @Test fun onlyTheVerifiedBundledGmailPatternIsExcludedFromTheInbox() = runBlocking<Unit> {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = "inbox-media-${UUID.randomUUID()}.db"
        val root = "/合成盘/模拟"
        val folder = "$root/Android/media/com.google.android.gm/Notifications"
        fun row(path: String) = Entry(
            path = path, name = path.substringAfterLast('/'), ext = path.substringAfterLast('.').lowercase(),
            kind = "音频", root = root, size = 64, modified = 100, added = 300
        )
        val tones = listOf(row("$folder/Tones/Tones.ogg"), row("$folder/Whistle/Whistle.OGG"),
            row("$folder/来信 [1]/来信 [1].ogg"), row("$folder/Shrink_ray/Shrink Ray.ogg"),
            row("$folder/Snap/Snappy.ogg"), row("$folder/Music_box/Music Box.ogg"))
        val kept = listOf(
            row("$folder/Tones/readme.ogg"), row("$folder/Tones/Tones.wav"), row("$folder/Tones/*.ogg"),
            row("$folder/Attachments/Tones/Tones.ogg"), row("$root/Download/Notifications/Tones/Tones.ogg"),
            row("$root/Android/media/com.example/Notifications/Tones/Tones.ogg"),
            row("$root/Download/Snappy.ogg"), row("$folder/Snap/a.ogg"),
            row("$root/Android/media/com.example/Notifications/Shrink_ray/Shrink Ray.ogg"),
            row("$folder/other/Music Box.ogg"), row("$folder/Music_box/Music Box.mp3"),
            row("$folder/Snap/extra/Snappy.ogg")
        )
        try {
            FileIndex(ctx, db).use { index ->
                index.setRoots(setOf(root))
                val key = index.begin(root, true)
                index.upsert(key, tones + kept)
                index.finish(key, true)
                val inbox = index.search("", Sort.NEWEST, 20, inbox = true)
                assertEquals(kept.map { it.path }.toSet(), inbox.map { it.path }.toSet())
                assertEquals((tones + kept).map { it.path }.toSet(),
                    index.search("", Sort.NEWEST, 20, kind = "音频").map { it.path }.toSet())
                assertEquals(setOf(tones[0].path, kept[0].path, kept[1].path, kept[2].path),
                    index.children("$folder/Tones", Sort.NAME, 20, 0, false).map { it.path }.toSet())
                assertEquals(setOf("$folder/Snap/Snappy.ogg", "$folder/Snap/a.ogg"),
                    index.children("$folder/Snap", Sort.NAME, 20, 0, false).map { it.path }.toSet())
                assertEquals(setOf("$folder/Snap/extra/Snappy.ogg", "$root/Download/Snappy.ogg"),
                    index.search("Snappy", Sort.NEWEST, 20, inbox = true).map { it.path }.toSet())
            }
        } finally {
            ctx.deleteDatabase(db)
        }
    }

    @Test fun bundledTonesStayInSearchAndBrowsingWithoutCrowdingOutDownloads() = runBlocking<Unit> {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val name = "local-inbox-${UUID.randomUUID()}.db"
        val root = "/synthetic"
        val app = "Android/media/com.google.android.gm"
        fun row(path: String, audio: Boolean = true) = Entry(
            path = "$root/$path", name = path.substringAfterLast('/'), ext = path.substringAfterLast('.'),
            kind = if (audio) "音频" else "文档", root = root, size = 64, modified = 100, added = 300
        )
        val tones = listOf(row("$app/Notifications/a.ogg"), row("$app/ALARMS/b.ogg"),
            row("Android/media/com.example/Ringtones/c.ogg"))
        val visible = listOf(row("Download/Notifications/d.ogg"), row("Notifications/e.ogg"),
            row("$app/Attachments/f.ogg"), row("$app/Notifications/g.pdf", false),
            row("$app/Notifications Backup/h.ogg"), row("$app/Attachments/Notifications/i.ogg"))
        try {
            FileIndex(ctx, name).use { index ->
                index.setRoots(setOf(root))
                val key = index.begin(root, true)
                index.upsert(key, visible + tones)
                index.finish(key, true)
                val inbox = index.search("", Sort.NAME, 20, inbox = true)
                assertEquals(visible.map { it.path }.toSet(), inbox.map { it.path }.toSet())
                assertEquals(visible.size + tones.size - 1, index.search("ext:ogg", Sort.NAME, 20).size)
                assertEquals(2, index.children("$root/$app/Notifications", Sort.NAME, 20, 0, false).size)
                assertEquals(visible.count { it.kind == "音频" },
                    index.search("", Sort.NAME, 20, inbox = true, kind = "音频").size)
            }
        } finally {
            ctx.deleteDatabase(name)
        }
    }
}
