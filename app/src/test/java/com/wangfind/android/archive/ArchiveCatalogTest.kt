package com.wangfind.android.archive

import com.wangfind.android.ops.ArchiveItem
import com.wangfind.android.ops.ArchiveRuleException
import com.wangfind.android.ops.FileOps
import com.wangfind.android.ops.OpTask
import com.wangfind.android.ops.SafeFiles
import com.wangfind.android.ops.ZipFiles
import com.wangfind.android.ops.ZipLimits
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.CancellationException
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ArchiveCatalogTest {
    @get:Rule val workspace = TemporaryFolder()

    private fun zip(root: File, vararg paths: String): File {
        val file = File(root, "测试.zip")
        ZipOutputStream(file.outputStream()).use { output ->
            paths.forEachIndexed { i, path ->
                output.putNextEntry(ZipEntry(path).apply { time = 1_700_000_000_000L })
                if (!path.endsWith('/')) output.write(ByteArray(i + 1) { (i + 1).toByte() })
                output.closeEntry()
            }
        }
        return file
    }

    @Test fun implicitFoldersAndLateDirectoryEntriesAreAggregatedOnlyOnce() {
        val root = workspace.newFolder("root").canonicalFile
        val ops = FileOps(listOf(root), workspace.newFolder("private"))
        val archive = zip(root, "资料/项目/毕业设计.PDF", "资料/记录.txt", "资料/", "空目录/", "安装包.apk")
        val before = archive.readBytes()
        val entries = ops.listArchive(archive)
        val catalog = ArchiveCatalog.build(entries)
        assertEquals(3, catalog.root.files)
        assertEquals(3, catalog.root.children)
        assertEquals(8L, catalog.root.size)
        assertEquals(3L, catalog["资料"]?.size)
        assertEquals(2, catalog["资料"]?.children)
        assertEquals(1, catalog["资料/项目"]?.files)
        assertNull(catalog["资料/项目"]?.item)
        assertEquals(0, catalog["空目录"]?.children)
        assertEquals(entries.filterNot { it.directory }.sumOf { it.packedSize }, catalog.root.packed)
        val first = entries.first()
        assertEquals(CRC32().apply { update(1) }.value, first.crc)
        assertEquals(ZipEntry.DEFLATED, first.method)
        assertTrue(first.modified > 0)
        val result = catalog.sorted(ArchiveOrder.NAME).page("资料", "", 0)
        assertEquals(listOf("项目", "记录.txt"), result.entries.map { it.name })
        assertArrayEquals(before, archive.readBytes())
        assertEquals(listOf(archive.name), root.list()!!.toList())
    }

    @Test fun smallPreviewsCheckTheLastEntryAndEveryImpliedDirectory() {
        val root = workspace.newFolder("root").canonicalFile
        val ops = FileOps(listOf(root), workspace.newFolder("private"))
        val traps = listOf(
            listOf("safe", "../outside"),
            listOf("safe", "/absolute"),
            listOf("safe", "a/b", "a"),
            listOf("safe", "a", "a/b"),
            listOf("safe", "a/", "A"),
            listOf("safe", "A/one", "a/two"),
            listOf("safe", "café/file", "cafe\u0301/file"),
            listOf("safe", ".wangfind-trash/data")
        )
        for (paths in traps) {
            val archive = zip(root, *paths.toTypedArray())
            assertThrows(ArchiveRuleException::class.java) { ops.listArchive(archive, 1) }
            assertThrows(IOException::class.java) { ops.unzip(archive, root, "output") }
            assertEquals(listOf(archive.name), root.list()!!.toList())
        }
    }

    @Test fun catalogLimitsApplyToImplicitParentsBytesNamesAndDirectorySize() {
        val root = workspace.newFolder("root").canonicalFile
        val safe = SafeFiles(listOf(root), workspace.newFolder("private"))
        val task = OpTask({}, { false })
        fun rejected(limits: ZipLimits, vararg names: String) {
            val archive = zip(root, *names)
            assertThrows(ArchiveRuleException::class.java) { ZipFiles(safe, limits).list(archive, 1, task) }
        }
        rejected(ZipLimits(entries = 2), "a/b/c")
        rejected(ZipLimits(bytes = 2), "a", "b")
        rejected(ZipLimits(nameChars = 5), "a/b/c")
        rejected(ZipLimits(depth = 2), "a/b/c")
        val oversized = zip(root, "a")
        RandomAccessFile(oversized, "rw").use { file ->
            file.seek(file.length() - 10)
            file.write(byteArrayOf(0, 0, 0, 3))
        }
        assertThrows(ArchiveRuleException::class.java) { ZipFiles(safe).list(oversized, 1, task) }
    }

    @Test fun pagedSearchPreservesLastMatchAndLocatesItInsideTheFolder() {
        val entries = List(50_000) { index ->
            ArchiveItem("文档-" + index.toString().padStart(5, '0') + ".pdf", index.toLong(), false)
        }
        val sorted = ArchiveCatalog.build(entries).sorted(ArchiveOrder.NAME)
        val end = sorted.page("", "ext:PDF", Int.MAX_VALUE, limit = 79)
        assertEquals(50_000, end.total)
        assertEquals(633, end.pages)
        assertEquals(72, end.entries.size)
        assertEquals("文档-49999.pdf", end.entries.last().name)
        val hit = sorted.page("", "文档 43210", 0).entries.single()
        val located = sorted.page("", "", 0, focus = hit.path)
        assertEquals(540, located.number)
        assertEquals(10, located.focusIndex)
        assertSame(hit, located.entries[located.focusIndex])
        assertThrows(IllegalArgumentException::class.java) { sorted.page("", "", 0, limit = 0) }
        assertThrows(IllegalArgumentException::class.java) { sorted.page("", "", 0, limit = 129) }
    }

    @Test fun literalUnicodeAndMultiFieldSearchDoNotTreatInputAsRegularExpressions() {
        val names = listOf(
            ArchiveItem("微信/课程（Ａ）/[1]%_ 毕业设计.PDF", 15, false, modified = 10),
            ArchiveItem("微信/毕设.zip", 50, false, modified = 1),
            ArchiveItem("课程/毕业设计.docx", 42, false, modified = 2)
        )
        val catalog = ArchiveCatalog.build(names)
        val sorted = catalog.sorted(ArchiveOrder.NAME)
        fun find(query: String) = sorted.page("课程", query, 0).entries.map { it.path }
        assertEquals(listOf(names.first().path), find("path:微信 课程(A) [1]%_ ext:pdf"))
        assertEquals(listOf(names.first().path), find("\"%_ 毕业设计\""))
        assertEquals(listOf(names[1].path), find("name:毕设 ext:pdf,ZIP"))
        assertEquals(listOf(names[2].path), find(""))
        assertTrue(find("[.*").isEmpty())
        assertEquals(listOf(50L, 42L, 15L), catalog.sorted(ArchiveOrder.SIZE)
            .page("", "ext:zip,docx,pdf", 0).entries.map { it.size })
        assertEquals(listOf(10L, 2L, 1L), catalog.sorted(ArchiveOrder.MODIFIED)
            .page("", "ext:zip,docx,pdf", 0).entries.map { it.modified })
    }

    @Test fun interruptedCatalogCreationSortingAndQueryStopBeforeReturningRows() {
        val entries = List(4096) { ArchiveItem("路径/文件-" + it + ".txt", 123, false) }
        fun stop(): () -> Unit {
            var checks = 0
            return { if (++checks == 2) throw CancellationException() }
        }
        assertThrows(CancellationException::class.java) { ArchiveCatalog.build(entries, stop()) }
        val catalog = ArchiveCatalog.build(entries)
        assertThrows(CancellationException::class.java) { catalog.sorted(ArchiveOrder.NAME, stop()) }
        val rows = catalog.sorted(ArchiveOrder.NAME)
        assertThrows(CancellationException::class.java) { rows.page("", "文件", 0, check = stop()) }
    }
}
