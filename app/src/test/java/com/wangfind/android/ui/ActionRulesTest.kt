package com.wangfind.android.ui

import com.wangfind.android.model.Action
import com.wangfind.android.model.DirectoryTarget
import com.wangfind.android.model.Entry
import com.wangfind.android.model.mayPurge
import com.wangfind.android.model.Op
import org.junit.Assert.*
import org.junit.Test

class ActionRulesTest {
    private val file = Entry("/Download/毕业设计.pdf", "毕业设计.pdf", ext = "pdf")
    private val archive = Entry("/Download/课件.zip", "课件.zip", ext = "zip")

    @Test fun creationKeepsFileAndDirectorySeparate() {
        val target = DirectoryTarget("/v/Download", "/v", "test", "4:8")
        assertEquals(Action.Create("测试", true, target),
            Panel.Name(Naming.DIRECTORY, target = target).toAction("测试"))
        assertEquals(Action.Create("空文件", false, target),
            Panel.Name(Naming.FILE, target = target).toAction("空文件"))
    }

    @Test fun archiveChoiceAppendsZipExactlyOnceAndAvoidsNamingAfterSourceZip() {
        val zip = Panel.Name(Naming.ZIP, listOf(file))
        assertEquals("毕业设计.zip", zip.initialName())
        assertEquals(Action.Do(Op.ZIP, listOf(file), "归档.zip"), zip.toAction("归档"))
        assertEquals(Action.Do(Op.ZIP, listOf(file), "归档.ZIP"), zip.toAction("归档.ZIP"))
        val zipAgain = Panel.Name(Naming.ZIP, listOf(archive))
        assertNotEquals(archive.name, zipAgain.initialName())
        val extract = Panel.Name(Naming.UNZIP, listOf(archive))
        assertEquals("课件", extract.initialName())
        assertEquals(Action.Do(Op.UNZIP, listOf(archive), "新课件"), extract.toAction("新课件"))
    }

    @Test fun batchRenamePreservesInputOrderAndNeverBecomesSingleRename() {
        val items = listOf(archive, file)
        val panel = Panel.Name(Naming.BATCH, items)
        assertEquals(Action.Do(Op.BATCH_RENAME, items, "作业"), panel.toAction("作业"))
        assertEquals(Action.Do(Op.RENAME, listOf(file), "作业.pdf"),
            Panel.Name(Naming.RENAME, listOf(file)).toAction("作业.pdf"))
    }

    @Test fun previewEligibilityRejectsIncompleteDownloadsAndDirectories() {
        assertTrue(file.canPreview())
        assertTrue(archive.canPreview())
        assertTrue(Entry("content://example/image", "照片", mime = "image/jpeg").canPreview())
        assertFalse(file.copy(pending = true).canPreview())
        assertFalse(file.copy(dir = true).canPreview())
        assertFalse(file.copy(ext = "bin", mime = "application/octet-stream").canPreview())
    }

    @Test fun localPreviewOptionsMatchTheActualReaderForNonstandardExtensions() {
        for (name in listOf("README", "LICENSE", "CHANGELOG", "配置.YAML", "代码.kts", "测试.AAB", "包.xapk", "数据.jsonl")) {
            assertTrue(name, Entry("/Download/$name", name).canPreview())
        }
        assertFalse(Entry("/Download/table.xyz", "table.xyz", mime = "application/pdf").canPreview())
        assertFalse(file.copy(incompatible = true).canPreview())
    }

    @Test fun restoreOnlyRowsBlockTheWholePermanentDeleteAction() {
        val verified = Entry("verified-slot", "报告.pdf", identity = "verified-slot")
        assertTrue(listOf(verified).mayPurge())
        assertFalse(emptyList<Entry>().mayPurge())
        for (old in listOf(verified.copy(identity = "lost"), verified.copy(identity = "different"),
                           verified.copy(identity = "", path = ""), verified.copy(pending = true),
                           verified.copy(incompatible = true))) {
            assertFalse(listOf(old).mayPurge())
            assertFalse(listOf(verified, old).mayPurge())
        }
    }
}
