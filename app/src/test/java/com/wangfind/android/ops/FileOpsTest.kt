package com.wangfind.android.ops

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** All writes are confined to fresh, synthetic per-test directories. */
class FileOpsTest {
    private val temp = Files.createTempDirectory("wangfind-ops-").toRealPath().toFile()
    private val first = dir(temp, "first")
    private val second = dir(temp, "second")
    private val receipts = dir(temp, "private")
    private val roots = listOf(first, second)
    private val ops = FileOps(roots, receipts)

    private fun dir(parent: File, name: String) = Files.createDirectory(File(parent, name).toPath()).toFile()
    private fun file(parent: File, name: String, text: String = "data") = File(parent, name).apply { writeText(text) }
    private fun fails(action: () -> Unit) = assertThrows(IOException::class.java) { action() }
    private fun noPartials(folder: File) = assertTrue(folder.listFiles()!!.none { it.name.startsWith(WORK) })
    private fun zip(vararg names: String): File = File(first, "input.zip").apply {
        ZipOutputStream(outputStream()).use { out ->
            names.forEach { name ->
                out.putNextEntry(ZipEntry(name))
                if (!name.endsWith('/')) out.write(byteArrayOf(1, 2, 3, 4))
                out.closeEntry()
            }
        }
    }

    @After fun cleanup() {
        Files.walkFileTree(temp.toPath(), object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.delete(file)
                return FileVisitResult.CONTINUE
            }
            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.delete(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }

    @Test fun createRenameCopyNestedAndSpecialNames() {
        val folder = ops.create(first, "文档 #_100%", true)
        val hidden = ops.create(folder, ".隐藏", true)
        val title = "中".repeat(80) + ".pdf"
        val source = ops.create(hidden, title, false)
        assertEquals(0L, source.length())
        val renamed = ops.rename(source, "毕业设计 [1] (终稿).pdf")
        renamed.writeBytes(ByteArray(380_000) { (it % 193).toByte() })
        dir(folder, "空目录")
        val copy = ops.copy(folder, second)
        assertArrayEquals(renamed.readBytes(), File(File(copy, hidden.name), renamed.name).readBytes())
        assertEquals(380_000L, ops.size(copy))
        assertTrue(File(copy, "空目录").isDirectory)
        assertTrue(renamed.isFile)
        assertFalse(source.exists())
        noPartials(second)
    }

    @Test fun unsafeNamesRootsAndSiblingPrefixesAreRejected() {
        val outside = file(dir(temp, "first-extra"), "secret")
        listOf("", " ", ".", "..", "../xx", "a/b", "a\\b", "\u0000", "x\nx",
            "中".repeat(86), TRASH.uppercase(), WORK + "reserved").forEach { name ->
            fails { ops.create(first, name, false) }
        }
        fails { ops.checked(outside) }
        fails { ops.checked(File(first, "../second")) }
        fails { ops.checked(File("relative")) }
        fails { ops.trash(first) }
        fails { ops.move(first, second) }
        fails { ops.rename(second, "bad") }
        assertEquals("data", outside.readText())
        assertTrue(first.listFiles()!!.isEmpty())
    }

    @Test fun symbolicLinksLoopsAndFakeTrashDoNotEscapeRoots() {
        val outside = dir(temp, "outside")
        val sentinel = file(outside, "safe")
        val loop = dir(first, "loop")
        Files.createSymbolicLink(File(loop, "again").toPath(), loop.toPath())
        Files.createSymbolicLink(File(first, "alias").toPath(), outside.toPath())
        Files.createSymbolicLink(File(first, TRASH).toPath(), outside.toPath())
        val source = file(first, "source")
        fails { ops.copy(loop, second) }
        fails { ops.size(loop) }
        fails { ops.create(File(first, "alias"), "bad", false) }
        fails { ops.checked(File(first, "alias/safe")) }
        fails { ops.trash(source) }
        assertTrue(source.isFile)
        assertEquals(listOf(sentinel.name), outside.list()!!.toList())
        noPartials(second)
    }

    @Test fun androidPrivateZonesAreExcludedButMediaRemainsWritable() {
        val android = dir(first, "Android")
        val media = dir(android, "media")
        val visible = file(media, "shared", "media")
        val ordinary = file(first, "source")
        for (name in listOf("data", "OBB", "Sandbox")) {
            fails { ops.create(android, name, true) }
            val hidden = dir(android, name)
            val other = file(hidden, "private", "untouched")
            fails { ops.checked(other) }
            fails { ops.trash(other) }
            fails { ops.copy(ordinary, hidden) }
            fails { ops.move(ordinary, hidden) }
            fails { ops.size(hidden) }
            assertEquals("untouched", other.readText())
        }
        assertEquals(5L, ops.size(android))
        assertEquals(9L, ops.size(first))
        assertEquals(android, ops.checked(android))
        fails { ops.trash(android) }
        fails { ops.rename(android, "other") }
        fails { ops.move(android, second) }
        fails { ops.zip(listOf(android), second, "all") }
        fails { ops.create(second, "ANDROID", true) }
        assertEquals("media", ops.copy(visible, second).readText())
        assertEquals("data", ops.move(ordinary, media).readText())
    }

    @Test fun copyAndZipIntoDescendantAreRejected() {
        val a = dir(first, "a")
        val b = dir(a, "b")
        fails { ops.copy(a, b) }
        fails { ops.move(a, b) }
        fails { ops.zip(listOf(a), b, "x") }
        assertTrue(b.listFiles()!!.isEmpty())
    }

    @Test fun sameVolumeMoveAndBatchRenameRollback() {
        val a = file(first, "a")
        val b = file(first, "b")
        val folder = dir(first, "out")
        val moved = ops.move(a, folder)
        assertFalse(a.exists())
        assertTrue(moved.exists())
        assertTrue(ops.listTrash().isEmpty())
        fails { ops.batchRename(linkedMapOf(moved to "c", b to "out")) }
        assertTrue(moved.exists())
        var stop = false
        val cancelling = FileOps(roots, receipts, { stop = it.files == 1L }, { stop })
        assertThrows(CancellationException::class.java) {
            cancelling.batchRename(linkedMapOf(moved to "one", b to "two"))
        }
        assertTrue(b.isFile && moved.isFile)
        assertFalse(File(folder, "one").exists())
        val renamed = ops.batchRename(linkedMapOf(moved to "one", b to "two"))
        assertEquals(listOf("one", "two"), renamed.map { it.name })
        assertTrue(renamed.all { it.isFile })
    }

    @Test fun conflictingTargetsAtStartAndPublishPreserveBothVersions() {
        val source = file(first, "x", "original")
        val existing = file(second, "x", "existing")
        assertThrows(FileAlreadyExistsException::class.java) { ops.move(source, second) }
        assertEquals("existing", existing.readText())
        val late = File(second, "new")
        val concurrent = FileOps(roots, receipts, progress = { if (!late.exists()) late.writeText("new owner") })
        assertThrows(FileAlreadyExistsException::class.java) { concurrent.move(source, second, late.name) }
        assertEquals("original", source.readText())
        assertEquals("new owner", late.readText())
        assertTrue(ops.listTrash().isEmpty())
        noPartials(second)
    }

    @Test fun concurrentClientsCanNeverReplaceEachOther() {
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val futures = listOf("a", "b").map { value ->
                pool.submit<Boolean> {
                    start.await()
                    try {
                        FileOps(roots, receipts).importStream(value.byteInputStream(), first, "one")
                        true
                    } catch (_: FileAlreadyExistsException) {
                        false
                    }
                }
            }
            start.countDown()
            assertEquals(1, futures.count { it.get(30, TimeUnit.SECONDS) })
            assertTrue(File(first, "one").readText() in listOf("a", "b"))
            noPartials(first)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun crossRootMoveVerifiesContentAndRetainsRestorableOriginal() {
        val folder = dir(first, "批量")
        file(folder, "一")
        file(folder, "二", "")
        val output = ops.move(folder, second)
        assertFalse(folder.exists())
        assertEquals("data", File(output, "一").readText())
        assertTrue(File(output, "二").isFile)
        val item = ops.listTrash().single()
        assertEquals(folder, item.original)
        assertEquals(4L, item.size)
        assertTrue(item.directory)
        assertEquals(folder, ops.restore(item.id))
        assertEquals("data", File(folder, "一").readText())
        assertTrue(output.isDirectory)
        assertTrue(ops.listTrash().isEmpty())
    }

    @Test fun moveDetectsContentChangeEvenWhenLengthAndTimestampAreRestored() {
        val source = file(first, "x", "old")
        val timestamp = Files.getLastModifiedTime(source.toPath())
        val moving = FileOps(roots, receipts, progress = {
            if (it.files == 1L) {
                source.writeText("new")
                Files.setLastModifiedTime(source.toPath(), timestamp)
            }
        })
        fails { moving.move(source, second) }
        assertEquals("new", source.readText())
        assertFalse(File(second, "x").exists())
        assertTrue(ops.listTrash().isEmpty())
        noPartials(second)
    }

    @Test fun interruptedCrossRootMoveDoesNotPublishOrDelete() {
        val source = File(first, "large").apply { writeBytes(ByteArray(655_360) { 7 }) }
        var stop = false
        val cancelling = FileOps(roots, receipts, { if (it.bytes > 0) stop = true }, { stop })
        assertThrows(CancellationException::class.java) { cancelling.move(source, second) }
        assertArrayEquals(ByteArray(655_360) { 7 }, source.readBytes())
        assertTrue(second.listFiles()!!.isEmpty())
    }

    @Test fun failedStreamWriteAndSuccessfulImportRespectCallerOwnership() {
        var closed = false
        val broken = object : InputStream() {
            var sent = false
            override fun read(): Int = throw IOException("simulated storage failure")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (sent) throw IOException("simulated storage failure")
                sent = true
                b[off] = 42
                return 1
            }
            override fun close() { closed = true }
        }
        fails { ops.importStream(broken, second, "broken") }
        assertFalse(closed)
        assertTrue(second.listFiles()!!.isEmpty())
        val input = object : ByteArrayInputStream("中文".toByteArray()) {
            override fun close() { closed = true }
        }
        assertEquals("中文", ops.importStream(input, second, "导入.md").readText())
        assertFalse(closed)
    }

    @Test fun privateReceiptsProtectRestoreAndConflictsCanBeRetried() {
        val source = file(first, "source")
        val entry = ops.trash(source)
        File(first, TRASH + "/" + entry.id + "/origin.txt").writeText("bad")
        assertFalse(ops.listTrash().single().metadataMissing)
        source.writeText("existing")
        assertThrows(FileAlreadyExistsException::class.java) { ops.restore(entry.id) }
        assertEquals("existing", source.readText())
        assertEquals("data", ops.restore(entry.id, "other").readText())
        assertEquals("existing", source.readText())
        assertTrue(ops.listTrash().isEmpty())
    }

    @Test fun recoveryAfterAppDataLossDoesNotTrustForgedRelativePaths() {
        val clean = file(first, "clean")
        val intact = ops.trash(clean)
        val entry = ops.trash(file(first, "original"))
        val newInstall = FileOps(roots, dir(temp, "fresh-private"))
        assertEquals(clean, newInstall.restore(intact.id))
        val origin = File(first, TRASH + "/" + entry.id + "/origin.txt")
        origin.writeText(origin.readText().replace("original", "../outside"))
        val damaged = newInstall.listTrash().single()
        assertTrue(damaged.metadataMissing)
        assertEquals(first, damaged.original.parentFile)
        fails { newInstall.purge(entry.id) }
        assertEquals("data", newInstall.restore(entry.id, "找回").readText())
        assertFalse(File(temp, "outside").exists())
        fails { ops.purge("../../first") }
    }

    @Test fun purgeStaysInChosenTrashSlotAndRejectsInsertedSymlinks() {
        val a = dir(first, "a")
        file(a, "a.txt")
        val firstId = ops.trash(a).id
        val otherId = ops.trash(file(first, "b")).id
        val sentinel = file(second, "keep")
        val injected = File(first, TRASH + "/" + firstId + "/data/link")
        Files.createSymbolicLink(injected.toPath(), sentinel.toPath())
        fails { ops.purge(firstId) }
        assertTrue(File(injected.parentFile, "a.txt").exists())
        Files.delete(injected.toPath())
        ops.purge(firstId)
        assertEquals(otherId, ops.listTrash().single().id)
        assertEquals("data", sentinel.readText())
        fails { ops.purge(firstId) }
    }

    @Test fun archiveRoundTripRetainsEmptyDirectoriesAndUnicode() {
        val folder = dir(first, "中文")
        dir(folder, "empty")
        file(folder, "特殊 %_#.txt", "内容")
        val zip = ops.zip(listOf(folder), second, "包")
        assertEquals("包.zip", zip.name)
        assertEquals(1, ops.listArchive(zip, 1).size)
        assertEquals(setOf("中文/", "中文/empty/", "中文/特殊 %_#.txt"),
            ops.listArchive(zip).map { it.path }.toSet())
        val output = ops.unzip(zip, second)
        assertTrue(File(output, "中文/empty").isDirectory)
        assertEquals("内容", File(output, "中文/特殊 %_#.txt").readText())
        assertThrows(FileAlreadyExistsException::class.java) { ops.unzip(zip, second) }
        noPartials(second)
    }

    @Test fun invalidPathsDuplicatesAndFileDirectoryConflictsNeverPublish() {
        val names = listOf("../escape", "a/../../escape", File(temp, "absolute").absolutePath, "\\absolute", "C:/windows",
            "a//name", "./dot", "a\\b", TRASH + "/fake", WORK + "x/fake")
        for (bad in names) {
            val archive = zip("ok", bad)
            fails { ops.unzip(archive, second) }
            assertTrue(bad, second.listFiles()!!.isEmpty())
        }
        fails { ops.unzip(zip("dup", "DUP"), second) }
        fails { ops.unzip(zip("x", "x/child"), second) }
        assertTrue(second.listFiles()!!.isEmpty())
        assertFalse(File(temp, "escape").exists())
    }

    @Test fun centralDirectoryTruncationAndBadCrcAreRejected() {
        val archive = zip("a")
        RandomAccessFile(archive, "rw").use { it.setLength(it.length() - 1) }
        fails { ops.unzip(archive, second) }
        val data = zip("a").readBytes()
        val central = (0..data.lastIndex - 4).first { i ->
            data[i] == 0x50.toByte() && data[i + 1] == 0x4b.toByte() &&
                data[i + 2] == 1.toByte() && data[i + 3] == 2.toByte()
        }
        data[central + 16] = (data[central + 16].toInt() xor 1).toByte()
        archive.writeBytes(data)
        fails { ops.unzip(archive, second) }
        assertTrue(second.listFiles()!!.isEmpty())
    }

    @Test fun extractionBudgetsIncludeImplicitDirectoriesAndActualByteCount() {
        val safe = SafeFiles(roots, receipts)
        val task = OpTask({}, { false })
        val small = ZipFiles(safe, ZipLimits(entries = 2, bytes = 6, depth = 4))
        fails { small.unpack(zip("a", "b"), second, "tooBig", task) }
        fails { small.unpack(zip("a/b/c"), second, "many", task) }
        fails { small.unpack(zip("a", "b", "c"), second, "count", task) }
        fails { small.unpack(zip("a/b/c/d/e"), second, "deep", task) }
        assertTrue(second.listFiles()!!.isEmpty())
    }

    @Test fun sparseLargeFilesUseLongSizesAndLostVolumesDoNotTriggerDeletion() {
        val size = 5L * 1024 * 1024 * 1024 + 17
        val file = File(first, "large")
        RandomAccessFile(file, "rw").use { it.setLength(size) }
        assertEquals(size, ops.size(first))
        val detached = File(temp, "detached")
        Files.move(first.toPath(), detached.toPath())
        fails { ops.move(file, second) }
        assertEquals(size, File(detached, file.name).length())
        assertTrue(second.listFiles()!!.isEmpty())
    }

    @Test fun spilledOwnershipPagesVerifyAndRemoveInReverseOrder() {
        val safe = SafeFiles(roots, receipts)
        val work = dir(first, WORK + "pagination")
        val output = File(work, "output").toPath()
        OwnedTree(safe, output).use { owned ->
            owned.directory(output)
            repeat(520) { i ->
                val child = output.resolve("条目-" + i)
                owned.directory(child)
                if (i % 100 == 0) {
                    owned.write(child.resolve("空文件")) { it.write(i) }
                }
            }
            owned.verify(OpTask({}, { false }))
            owned.erase(null)
        }
        assertTrue(work.listFiles()!!.isEmpty())
        assertTrue(receipts.listFiles()!!.isEmpty())
    }

    @Test fun injectedChildRemainsAfterCancelledDirectoryCopy() {
        val source = dir(first, "tree")
        file(source, "a")
        var stop = false
        lateinit var inserted: File
        val client = FileOps(roots, receipts, {
            if (it.files == 1L) {
                val work = second.listFiles()!!.single { f -> f.name.startsWith(WORK) }
                inserted = file(File(work, "output"), "foreign", "unrelated")
                stop = true
            }
        }, { stop })
        assertThrows(CancellationException::class.java) { client.copy(source, second) }
        assertEquals("unrelated", inserted.readText())
        assertEquals("data", File(source, "a").readText())
        assertFalse(File(second, "tree").exists())
    }

    @Test fun externallyChangedBytesWithRestoredTimestampCannotBePublishedOrErased() {
        val source = file(first, "source", "old")
        lateinit var staged: File
        val client = FileOps(roots, receipts, progress = {
            if (it.files == 1L) {
                val work = second.listFiles()!!.single { f -> f.name.startsWith(WORK) }
                staged = File(work, "output")
                val time = Files.getLastModifiedTime(staged.toPath())
                staged.writeText("new")
                Files.setLastModifiedTime(staged.toPath(), time)
            }
        })
        fails { client.copy(source, second) }
        assertEquals("new", staged.readText())
        assertEquals("old", source.readText())
        assertFalse(File(second, "source").exists())
    }

    @Test fun sameSizeReplacementInTrashCanBeRecoveredButNotPurged() {
        val row = ops.trash(file(first, "source", "old"))
        val data = File(first, TRASH + "/" + row.id + "/data")
        val stamp = Files.getLastModifiedTime(data.toPath())
        val original = File(first, "saved")
        Files.move(data.toPath(), original.toPath())
        data.writeText("new")
        Files.setLastModifiedTime(data.toPath(), stamp)
        fails { ops.purge(row.id) }
        assertEquals("new", ops.restore(row.id).readText())
        assertEquals("old", original.readText())
    }

    @Test fun permanentRemovalStopsIfAnotherChildIsSwappedDuringProgress() {
        val folder = dir(first, "tree")
        file(folder, "one", "original")
        file(folder, "two", "original")
        val row = ops.trash(folder)
        val root = File(first, TRASH + "/" + row.id + "/data")
        val saved = File(first, "saved")
        lateinit var swapped: File
        val client = FileOps(roots, receipts, progress = {
            if (it.files == 1L) {
                swapped = root.listFiles()!!.single()
                Files.move(swapped.toPath(), saved.toPath())
                swapped.writeText("unrelated")
            }
        })
        fails { client.purge(row.id) }
        assertEquals("unrelated", swapped.readText())
        assertEquals("original", saved.readText())
    }

    @Test fun legacyReceiptsStillRestoreButNeverAuthorizePermanentRemoval() {
        val item = ops.trash(file(first, "old.txt", "saved"))
        val sharedRecord = File(first, TRASH + "/" + item.id + "/origin.txt")
        val privateRecord = File(receipts, item.id + ".txt")
        for (version in 1..2) {
            val fields = sharedRecord.readText().split('\n').toMutableList()
            fields[0] = "WangFind/" + version
            privateRecord.writeText(fields.take(version + 5).joinToString("\n"))
            fails { ops.purge(item.id) }
            assertTrue(ops.listTrash().single().metadataMissing)
        }
        assertEquals("saved", ops.restore(item.id).readText())
    }

    @Test fun postPublicationEditOfTheOriginalCannotBeMovedToTrash() {
        val source = file(first, "report.txt", "old")
        val target = File(second, source.name)
        var changed = false
        val client = FileOps(roots, receipts, cancelled = {
            if (!changed && target.isFile) {
                changed = true
                val stamp = Files.getLastModifiedTime(source.toPath())
                source.writeText("new")
                Files.setLastModifiedTime(source.toPath(), stamp)
            }
            false
        })
        fails { client.move(source, second) }
        assertTrue(changed)
        assertEquals("new", source.readText())
        assertEquals("old", target.readText())
        assertTrue(ops.listTrash().isEmpty())
    }

    @Test fun interruptionAfterPublicationRetainsBothCopies() {
        val source = file(first, "moved", "payload")
        val target = File(second, source.name)
        val client = FileOps(roots, receipts, cancelled = { target.isFile })
        assertThrows(CancellationException::class.java) { client.move(source, second) }
        assertEquals("payload", source.readText())
        assertEquals("payload", target.readText())
        assertTrue(ops.listTrash().isEmpty())
        noPartials(second)
    }

    @Test fun interruptedOldStagingIsNeitherExposedNorErasedAutomatically() {
        val folder = dir(first, WORK + "aborted")
        val partial = file(folder, "output")
        fails { ops.checked(partial) }
        assertEquals(0L, ops.size(first))
        ops.copy(file(second, "new"), first)
        assertEquals("data", partial.readText())
    }
}
