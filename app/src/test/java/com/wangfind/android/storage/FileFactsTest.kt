package com.wangfind.android.storage

import com.wangfind.android.model.Entry
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class FileFactsTest {
    private val pdf = File("/volume/Download/毕业设计.pdf")
    private val old = Entry(pdf.path, pdf.name, modified = 4000, identity = "1:2", size = 4, seen = 5000)

    @Test fun volumeMountCannotHideFilesOrInventAnApplicationSource() {
        val mount = "/tmp/.volumes/WeChat/primary"
        fun fact(path: String) = FileFacts.entry(File(mount, path), mount, false, 4, 1L, "1:9", 2L)
        val user = fact("报告.pdf")
        assertFalse(user.hidden)
        assertEquals("未知", user.source)
        assertEquals("下载", fact("Download/报告.pdf").source)
        assertTrue(fact("data/cache/old.pdf").hidden)
        assertTrue(fact(".cache/old.pdf").hidden)
        assertTrue(fact("cache/secret.pdf").hidden)
        assertTrue(fact(".config").hidden)
    }

    @Test fun baselineAndNewOldDatedFilesUseDifferentClocks() {
        val baseline = old.copy(baseline = true)
        assertEquals(4000L, baseline.eventTime)
        val new = FileFacts.entry(pdf, "/volume", false, 4, 4000, "1:9", 20000, old = baseline)
        assertEquals(20000L, new.seen)
        assertEquals(0L, new.added)
        assertEquals(20000L, new.eventTime)
        assertFalse(new.baseline)
        val withSystem = FileFacts.entry(pdf, "/volume", false, 4, 4000, "1:2", 20000,
            MediaHint(added = 4800), baseline)
        assertEquals(4800L, withSystem.eventTime)
        assertEquals(5000L, withSystem.seen)
        assertEquals("文档", withSystem.kind)
        assertTrue(withSystem.baseline)
    }

    @Test fun userNamedFilesDoNotEstablishOwnership() {
        val unknown = FileFacts.entry(File("/volume/微信 ChatGPT.zip"), "/volume", false, 1, 0, "", 1)
        assertEquals("未知", unknown.source)
        assertEquals(0, unknown.confidence)
        assertEquals("下载", FileFacts.source("/volume/Download", null).source)
        assertEquals("微信", FileFacts.source("/volume/Android/media/com.tencent.mm/Weixin", null).source)
        assertEquals("QQ", FileFacts.source("/volume/tencent/QQfile_recv", null).source)
        assertEquals("蓝牙", FileFacts.source("/volume/Bluetooth", null).source)
        assertEquals("ChatGPT", FileFacts.source("/volume/Download", "com.openai.chatgpt").source)
        assertTrue(FileFacts.source("/volume/Download/微信", null).confidence < 90)
        assertTrue(FileFacts.source("/volume/Download", "com.huawei.browser").confidence >= 90)
    }

    @Test fun temporaryAndPendingFilesStayOutOfInbox() {
        for (name in listOf("a.TMP", "a.part", "a.crdownload", "a.download", "a.aria2",
            ".pending-392-321", "~$" + "word.docx", "a.opdownload", "a.PARTIAL")) {
            assertTrue(name, FileFacts.temporary(name))
        }
        assertFalse(FileFacts.temporary("临时.tmp.pdf"))
        assertTrue(FileFacts.entry(pdf, "/volume", false, 0, 10, "", 11, MediaHint(pending = true)).pending)
        assertTrue(FileFacts.entry(pdf, "/volume", false, 0, 10, "", 11, MediaHint(trashed = true)).hidden)
        assertTrue(FileFacts.noisy("/a/Cache/b"))
        assertFalse(FileFacts.noisy("/a/缓存说明"))
        assertTrue(FileFacts.hidden("/a/.thumb/b"))
        assertFalse(FileFacts.hidden("/a.f/b"))
    }

    @Test fun globIgnoreCannotTreatRegularExpressionsAsCodeOrCrossPrefix() {
        val rules = IgnoreRules(listOf("/volume/cache", "*.bak", "draft?.txt", "Android/media/skip", "[a].PDF"))
        assertTrue(rules.excludes(File("/volume/cache/file.pdf")))
        assertFalse(rules.excludes(File("/volume/cacheable/file.pdf")))
        assertTrue(rules.excludes(File("/user/a/a.BAK")))
        assertTrue(rules.excludes(File("/user/Android/media/skip")))
        assertTrue(rules.excludes(File("/user/draft1.txt")))
        assertFalse(rules.excludes(File("/user/draft11.txt")))
        assertTrue(rules.excludes(File("/user/[a].pdf")))
        assertFalse(rules.excludes(File("/user/a.pdf")))
    }

    @Test fun extensionAndMimeAreBoundedAndCaseInsensitive() {
        assertEquals("pdf", FileFacts.extension("a.b.PDF"))
        assertEquals("", FileFacts.extension(".profile"))
        assertEquals("application/pdf", FileFacts.mime("A.PDF", "bad\nmime"))
        assertEquals("图片", FileFacts.kind("JpG"))
        assertEquals("压缩包", FileFacts.kind("zip"))
        assertEquals("其他", FileFacts.kind("special"))
    }

    @Test fun stableObservationIsRequiredAcrossEventsRestartsAndZeroLength() {
        val gate = Stability(1000)
        val first = Facts(false, 0, 123, "1:2")
        fun settle(now: Long, attrs: Facts = first, prev: Entry? = null, closed: Boolean = false) =
            gate.waitFor(pdf.path, attrs, prev, false, false, closed, now)
        assertTrue(settle(0))
        assertTrue(settle(999))
        assertFalse(settle(1000))
        assertTrue(settle(1010))
        val changed = first.copy(bytes = 11)
        assertTrue(settle(2020, changed))
        assertTrue(settle(2600, changed))
        assertFalse(settle(2601, changed, closed = true))
        assertFalse(settle(9000, Facts(false, 4, 4000, "1:2"), old))
        assertTrue(settle(9001, Facts(false, 4, 4000, "1:2"), old.copy(pending = true)))
        assertFalse(gate.waitFor(pdf.path, changed, null, false, true, false, 0))
        assertTrue(Stability(1000).waitFor(pdf.path, changed, null, false, false, false, 5000))
    }
}
