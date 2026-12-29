package com.wangfind.android.index

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Sort
import com.wangfind.android.storage.FileFacts
import java.time.LocalDate
import java.time.ZoneId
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
class QueryComposerNativeTest {
    @Test fun suggestionsOnlyIncludeAvailableReadyFilesAndUseLiteralPrefixes() = runBlocking<Unit> {
        val context: Context = ApplicationProvider.getApplicationContext()
        val database = "query-options-" + UUID.randomUUID() + ".db"
        val index = FileIndex(context, database)
        val root = "/wf-options/0"
        val sibling = "/wf-options/01"
        fun entry(name: String, source: String, volume: String = root): Entry {
            val ext = FileFacts.extension(name)
            return Entry(path = "$volume/$name", name = name, ext = ext,
                kind = FileFacts.kind(ext), source = source, root = volume)
        }
        try {
            index.setRoots(setOf(root, sibling))
            val current = index.begin(root, true)
            index.upsert(current, listOf(
                entry("one.PDF", "My Reader"), entry("two.pdf", "My Reader"),
                entry("image.png", "My Reader"), entry("install.apk", "Store"),
                entry("noExtension", ""), entry("hidden.pvt", "Hidden").copy(hidden = true),
                entry("received.pend", "Pending").copy(pending = true),
                entry("directory.pdir", "Folder").copy(dir = true, kind = "文件夹")
            ))
            index.finish(current, true)
            val other = index.begin(sibling, true)
            index.upsert(other, listOf(entry("remote.psd", "Offline", sibling)))
            index.finish(other, true)
            assertEquals(listOf("apk", "pdf", "png", "psd"), index.extensionLabels())
            assertEquals(listOf("My Reader", "Offline", "Store"), index.sourceLabels())
            index.setRoots(setOf(root))
            assertEquals(listOf("My Reader", "Store"), index.sourceLabels())
            assertEquals(listOf("apk", "pdf", "png"), index.extensionLabels())
            assertEquals(listOf("pdf", "png"), index.extensionLabels(".P"))
            assertEquals(listOf("pdf"), index.extensionLabels(" ＰＤ "))
            assertEquals(listOf("pdf", "png", "pvt"), index.extensionLabels("p", includeHidden = true))
            for (prefix in listOf("f", "apkk", "p%", "_", "p'", "ps", "pe", "pdi")) {
                assertEquals(prefix, emptyList<String>(), index.extensionLabels(prefix, includeHidden = true))
            }
            val application = requireNotNull(QueryComposer.put("", QueryField.TYPE, "应用"))
            assertEquals("install.apk", index.search(application, Sort.NAME, 5).single().name)
            for (ext in listOf("pdf", "jpg", "mp4", "mp3", "zip", "apk", "apks", "xapk", "aab", "unknown")) {
                val kind = FileFacts.kind(ext)
                assertEquals(kind, SearchQuery.parse(requireNotNull(QueryComposer.put("", QueryField.TYPE, kind)))
                    .values.single())
            }
            index.setRoots(emptySet())
            assertEquals(emptyList<String>(), index.sourceLabels())
            assertEquals(emptyList<String>(), index.extensionLabels(includeHidden = true))
        } finally {
            index.close()
            context.deleteDatabase(database)
        }
    }

    @Test fun downloadDocumentTodayAndIndependentEditsReachTheRealSearchPlanner() = runBlocking<Unit> {
        val context: Context = ApplicationProvider.getApplicationContext()
        val database = "query-composer-" + UUID.randomUUID() + ".db"
        val index = FileIndex(context, database)
        val root = "/wf-composer"
        val folder = "Download/课程 \"资料\""
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val noon = today.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        val yesterday = today.minusDays(1).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        fun row(parent: String, name: String, kind: String, timestamp: Long): Entry = Entry(
            path = "$root/$parent/$name", name = name, kind = kind, ext = name.substringAfterLast('.'),
            added = timestamp, modified = timestamp, seen = timestamp, root = root
        )
        try {
            index.setRoots(setOf(root))
            val scan = index.begin(root, true)
            index.upsert(scan, listOf(
                row(folder, "一.pdf", "文档", noon),
                row("$folder/子目录", "二.doc", "文档", noon + 59_999),
                row(folder, "三.txt", "文档", noon + 60_000),
                row(folder, "昨日.pdf", "文档", yesterday),
                row(folder, "照片.jpg", "图片", noon),
                row("Documents", "其他.pdf", "文档", noon)
            ))
            index.finish(scan, true)

            suspend fun results(query: String?): Set<String> =
                index.search(requireNotNull(query), Sort.NEWEST, 12).map { it.name }.toSet()
            val path = requireNotNull(QueryComposer.put("", QueryField.PATH, "$root/$folder"))
            val docs = requireNotNull(QueryComposer.put(path, QueryField.TYPE, "文档"))
            val all = requireNotNull(QueryComposer.put(docs, QueryField.DATE, "今天"))
            val expected = setOf("一.pdf", "二.doc", "三.txt")
            assertEquals(expected, results(all))
            assertEquals(expected + "其他.pdf", results(QueryComposer.remove(all, 0)))
            assertEquals(expected + "照片.jpg", results(QueryComposer.remove(all, 1)))
            assertEquals(expected + "昨日.pdf", results(QueryComposer.remove(all, 2)))
            assertEquals(setOf("昨日.pdf"), results(QueryComposer.put(all, QueryField.DATE, "昨天", 2)))
            assertEquals(setOf("照片.jpg"), results(QueryComposer.put(all, QueryField.TYPE, "图片", 1)))
            val minute = today.toString() + "T12:00"
            assertEquals(expected - "三.txt", results(QueryComposer.putRange(all, QueryField.DATE, minute, minute, 2)))
            assertEquals(setOf("三.txt"), results(QueryComposer.put(all, QueryField.MODIFIED, ">$minute")))
        } finally {
            index.close()
            context.deleteDatabase(database)
        }
    }
}
