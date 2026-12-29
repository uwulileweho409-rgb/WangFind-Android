package com.wangfind.android.ops

import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Real FileOps and real files under disposable roots. No Android storage or production receipt paths. */
class Dev14OperationsStressTest {
    @get:Rule val temp: TemporaryFolder = TemporaryFolder.builder().assureDeletion().build()
    private val first by lazy { temp.newFolder("internal").canonicalFile }
    private val second by lazy { temp.newFolder("external").canonicalFile }
    private val receipts by lazy { temp.newFolder("private").canonicalFile }
    private val roots get() = listOf(first, second)
    private val ops by lazy { FileOps(roots, receipts) }

    private fun File.folder(name: String) = File(this, name).apply { assertTrue(mkdirs()) }
    private fun File.fixture(name: String, bytes: ByteArray) = File(this, name).apply {
        assertTrue(createNewFile())
        writeBytes(bytes)
    }
    private fun File.matches(bytes: ByteArray) {
        assertTrue(isFile)
        assertArrayEquals(bytes, readBytes())
    }

    private fun label(i: Int) = when (i % 5) {
        0 -> "空文件-$i.txt"
        1 -> "论文 #$i (定稿) + 100%_['&'].md"
        2 -> "影像-$i-Καλημέρα-混合.bin"
        3 -> "笔记-$i-e\u0301-🌌.dat"
        else -> "长名-$i-" + "章节".repeat(36) + "-END.txt"
    }
    private fun sample(i: Int) = when (i % 5) {
        0 -> byteArrayOf()
        1 -> "望寻 · sample $i\r\n下一行".toByteArray()
        2 -> ByteArray(1024 + i) { (it * 31 + i).toByte() }
        3 -> byteArrayOf(0, i.toByte(), -1, 0)
        else -> "long name $i".toByteArray()
    }

    private fun slot(item: TrashEntry, root: File) = File(root, "$TRASH/${item.id}")
    private fun local(item: TrashEntry) = File(receipts, "${item.id}.txt")

    private fun verifyReceipt(item: TrashEntry, source: File, bytes: ByteArray) {
        assertEquals(source, item.original)
        assertFalse(source.exists())
        assertTrue(item.receiptPairIntact && !item.metadataMissing && !item.directory)
        assertEquals(bytes.size.toLong(), item.size)
        assertEquals(item, FileOps(roots, receipts).listTrash().single())
        File(slot(item, first), "data").matches(bytes)
        val proof = local(item).readBytes()
        assertEquals(item.id, proof.decodeToString().lines()[1])
        File(slot(item, first), "origin.txt").matches(proof)
    }

    private fun verifyRetired(item: TrashEntry) {
        assertFalse(slot(item, first).exists())
        assertFalse(local(item).exists())
        assertTrue(ops.listTrash().isEmpty())
    }

    private fun noStagingFiles() {
        assertTrue(roots.none { root -> root.walkTopDown().any { it.name.startsWith(WORK) } })
        assertTrue(requireNotNull(receipts.listFiles()).isEmpty())
    }

    /** Only successful FileOps calls are timed. Checks and fixture creation are outside the intervals. */
    private class Samples {
        private val times = linkedMapOf<String, MutableList<Long>>()
        fun <T> run(name: String, action: () -> T): T {
            val start = System.nanoTime()
            val output = action()
            val elapsed = System.nanoTime() - start
            times.getOrPut(name) { mutableListOf() }.add(elapsed)
            return output
        }
        fun verifyAndReport(rounds: Int) {
            assertEquals(setOf("copy", "move", "rename", "trash", "restore", "purge"), times.keys)
            for ((name, values) in times) {
                assertEquals(if (name == "trash") rounds * 2 else rounds, values.size)
                val sorted = values.sorted()
                fun rank(percent: Int) = sorted[(percent * sorted.size + 99) / 100 - 1]
                println("WF_OP op=$name count=${values.size} p50_ns=${rank(50)} p95_ns=${rank(95)}")
                if (java.lang.Boolean.getBoolean("wfOpsSamples")) {
                    println("WF_OP_SAMPLES op=$name ns=${values.joinToString(",")}")
                }
            }
        }
    }

    @Test fun oneHundredVerifiedRoundTripsAndDeniedMutations() {
        val sourceDir = first.folder("资料/中文层/2026")
        val copies = first.folder("复制目标")
        val moved = first.folder("移动目标/二层")
        val sentinel = "never overwrite".toByteArray()
        val occupied = sourceDir.fixture("保留.txt", sentinel)
        val denied = FileOps(roots, receipts).onCommitCheck { throw SecurityException("test grant revoked") }
        val samples = Samples()
        val rounds = 100
        val ids = mutableSetOf<String>()
        repeat(rounds) { i ->
            val bytes = sample(i)
            val source = sourceDir.fixture(label(i), bytes)
            fun preserved() {
                source.matches(bytes)
                occupied.matches(sentinel)
                assertTrue(ops.listTrash().isEmpty())
            }
            assertThrows(FileAlreadyExistsException::class.java) { ops.copy(source, sourceDir, occupied.name) }
            preserved()
            assertThrows(FileAlreadyExistsException::class.java) { ops.move(source, sourceDir, occupied.name) }
            preserved()
            assertThrows(FileAlreadyExistsException::class.java) { ops.rename(source, occupied.name) }
            preserved()
            assertThrows(SecurityException::class.java) { denied.trash(source) }
            preserved()

            val copy = samples.run("copy") { ops.copy(source, copies) }
            assertEquals(File(copies, source.name), copy)
            copy.matches(bytes)
            source.matches(bytes)
            val renamed = samples.run("rename") { ops.rename(copy, "改-${source.name}") }
            assertFalse(copy.exists())
            assertEquals(File(copies, "改-${source.name}"), renamed)
            renamed.matches(bytes)
            val target = samples.run("move") { ops.move(renamed, moved) }
            assertFalse(renamed.exists())
            assertEquals(File(moved, renamed.name), target)
            target.matches(bytes)
            preserved()

            val original = samples.run("trash") { ops.trash(source) }
            assertTrue(ids.add(original.id))
            verifyReceipt(original, source, bytes)
            assertThrows(FileAlreadyExistsException::class.java) { ops.restore(original.id, occupied.name) }
            verifyReceipt(original, source, bytes)
            occupied.matches(sentinel)
            assertEquals(source, samples.run("restore") { ops.restore(original.id) })
            verifyRetired(original)
            preserved()

            val duplicate = samples.run("trash") { ops.trash(target) }
            assertTrue(ids.add(duplicate.id))
            verifyReceipt(duplicate, target, bytes)
            assertThrows(SecurityException::class.java) { denied.purge(duplicate.id) }
            verifyReceipt(duplicate, target, bytes)
            samples.run("purge") { ops.purge(duplicate.id) }
            verifyRetired(duplicate)
            assertFalse(target.exists())
            preserved()
        }
        assertEquals(2 * rounds, ids.size)
        repeat(rounds) { i -> File(sourceDir, label(i)).matches(sample(i)) }
        assertTrue(requireNotNull(copies.listFiles()).isEmpty())
        assertTrue(requireNotNull(moved.listFiles()).isEmpty())
        noStagingFiles()
        samples.verifyAndReport(rounds)
        println("WF_OP_CONTROL conflicts=${rounds * 4} denied=${rounds * 2} unique_receipts=${ids.size}")
    }

    @Test fun thousandItemBatchRejectsConflictsRollsBackThenPublishesExactlyOnce() {
        val folders = List(20) { first.folder("批量/${it / 5}/第${it}组") }
        val files = List(1000) { i -> folders[i % folders.size].fixture(label(i), sample(i)) }
        val targets = files.mapIndexed { i, file -> File(file.parentFile, "新-$i-${file.name}") }
        val plan = files.zip(targets.map { it.name }).toMap()
        assertEquals(1000, plan.size)
        val blocker = folders.last().fixture("同名.bin", byteArrayOf(31))
        val publications = mutableListOf<File>()
        ops.onPublished { file, _ -> publications.add(file) }
        fun intact() {
            assertTrue(publications.isEmpty())
            blocker.matches(byteArrayOf(31))
            files.forEachIndexed { i, file -> file.matches(sample(i)) }
            assertTrue(targets.none { it.exists() })
        }
        assertThrows(FileAlreadyExistsException::class.java) {
            ops.batchRename(plan + (files.last() to blocker.name))
        }
        intact()
        var completed = 0L
        val partial = FileOps(roots, receipts, { completed = it.files }, { completed == 500L })
            .onPublished { file, _ -> publications.add(file) }
        assertThrows(CancellationException::class.java) { partial.batchRename(plan) }
        assertEquals(500L, completed)
        intact()
        assertEquals(targets, ops.batchRename(plan))
        assertEquals(targets, publications)
        targets.forEachIndexed { i, file -> file.matches(sample(i)) }
        assertTrue(files.none { it.exists() })
        blocker.matches(byteArrayOf(31))
        noStagingFiles()
        println("WF_BATCH items=${plan.size} conflicts=1 rolled_back=$completed published=${publications.size}")
    }

    @Test fun crossRootMoveHonoursConflictCancellationAndVerifiedRecovery() {
        // Separate authorized roots force FileOps' verified-copy branch even on one host device.
        val bytes = ByteArray(524_297) { (it * 53).toByte() }
        val source = first.fixture("跨卷.dat", bytes)
        val occupied = second.fixture("已存在.dat", byteArrayOf(9))
        assertThrows(FileAlreadyExistsException::class.java) { ops.move(source, second, occupied.name) }
        occupied.matches(byteArrayOf(9))
        source.matches(bytes)
        for (move in listOf(false, true)) {
            var written = 0L
            val interrupted = FileOps(roots, receipts, { written = it.bytes }, { written > 0 })
            assertThrows(CancellationException::class.java) {
                if (move) interrupted.move(source, second) else interrupted.copy(source, second)
            }
            assertTrue(written in 1L until bytes.size.toLong())
            source.matches(bytes)
            assertFalse(File(second, source.name).exists())
            assertTrue(ops.listTrash().isEmpty())
            noStagingFiles()
        }
        val early = File(second, "取消后保留.dat")
        val interrupted = FileOps(roots, receipts, cancelled = { early.exists() })
        val failure = assertThrows(PublishedMoveCancellation::class.java) {
            interrupted.move(source, second, early.name)
        }
        assertEquals(early, failure.destination)
        early.matches(bytes)
        source.matches(bytes)
        assertTrue(ops.listTrash().isEmpty())
        noStagingFiles()
        val target = ops.move(source, second)
        assertEquals(File(second, source.name), target)
        target.matches(bytes)
        val recovery = ops.listTrash().single()
        verifyReceipt(recovery, source, bytes)
        assertEquals(source, ops.restore(recovery.id))
        verifyRetired(recovery)
        source.matches(bytes)
        target.matches(bytes)
        early.matches(bytes)
        occupied.matches(byteArrayOf(9))
        noStagingFiles()
        println("WF_CROSS_ROOT moves=1 restored=1 conflicts=1 interrupted_writes=2 cancelled_after_publish=1")
    }
}
