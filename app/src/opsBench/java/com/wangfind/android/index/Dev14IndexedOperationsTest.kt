package com.wangfind.android.index

import com.wangfind.android.ListingFileIdentity
import com.wangfind.android.WangFind
import com.wangfind.android.jobs.Command
import com.wangfind.android.jobs.OpResult
import com.wangfind.android.jobs.QueueGrantFixture
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Op
import com.wangfind.android.model.Sort
import com.wangfind.android.ops.FileOps
import com.wangfind.android.storage.Boundaries
import com.wangfind.android.storage.DirectoryBook
import com.wangfind.android.storage.MediaCatalog
import com.wangfind.android.storage.Request
import com.wangfind.android.storage.Scanner
import com.wangfind.android.storage.Volumes
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/**
 * Opt in with -PwfOpsBench=true. Host API 31 + native SQLite, not a device/UI benchmark.
 * Only the secondary volume has generated metadata. File commands always use a real
 * indexed primary file. Direct FileOps controls use a third, separate temporary tree.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = WangFind::class, shadows = [ListingFileIdentity::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class Dev14IndexedOperationsTest : QueueGrantFixture() {
    private val index get() = app.index
    private val payload = "望寻 dev14 · synthetic".toByteArray()
    private val repeats = 21

    private class Samples(val n: Int) {
        private val values = linkedMapOf<String, MutableList<Long>>()
        suspend fun <T> measure(label: String, block: suspend () -> T): T {
            val start = System.nanoTime()
            val result = block()
            val elapsed = System.nanoTime() - start
            values.getOrPut(label) { mutableListOf() }.add(elapsed)
            return result
        }

        fun report(count: Int) {
            assertEquals(14, values.size)
            for ((label, raw) in values) {
                assertEquals(label, count, raw.size)
                val sorted = raw.sorted()
                fun rank(p: Int) = sorted[(raw.size * p + 99) / 100 - 1]
                println("WF_IDX_OP n=$n case=$label count=$count p50_ns=${rank(50)} " +
                    "p95_ns=${rank(95)} ns=${raw.joinToString(",")}")
            }
        }
    }

    private fun name(i: Int) = i.toString().padStart(6, '0') +
        if (i % 32 == 0) "-毕业设计.pdf" else "-资料.pdf"

    private fun generated(i: Int): Entry {
        val filename = name(i)
        return Entry("${card.path}/Documents/$filename", filename, root = card.path, identity = "card:$i",
            size = if (i % 8 == 0) 112L shl 20 else i.toLong(), modified = 1_700_000_000_000L + i * 1000L,
            mime = "application/pdf", kind = "文档", ext = "pdf")
    }

    private suspend fun grow(from: Int, limit: Int): Long {
        val start = System.nanoTime()
        val batch = index.begin(card.path, full = from == 0)
        for (offset in from until limit step 256) {
            index.upsert(batch, List(minOf(256, limit - offset)) { generated(offset + it) })
        }
        index.finish(batch, true)
        return System.nanoTime() - start
    }

    private suspend fun pages(samples: Samples) {
        suspend fun page(label: String, query: String, offset: Int, stride: Int) {
            val expected = (0 until samples.n - 1 step stride).asSequence().drop(offset).take(72).map(::name).toList()
            check(expected.isNotEmpty())
            suspend fun read() = index.search(query, Sort.NAME, 72, offset)
            assertEquals(expected, read().map { it.name })
            repeat(repeats) {
                val result = samples.measure(label) { read() }
                assertEquals(expected, result.map { it.name })
                assertTrue(result.all { it.root == card.path && !it.pending && it.id > 0 })
            }
        }
        page("pdf_first", "ext:pdf", 0, 1)
        page("pdf_next", "ext:pdf", 72, 1)
        page("chinese", "毕业设计", 0, 32)
        page("initials", "bysj", 0, 32)
        page("size", "size:>100MB", 0, 8)
    }

    private suspend fun submit(command: Command.Files, collision: String? = null): OpResult =
        withTimeout(20_000) {
            coroutineScope {
                val result = async(start = CoroutineStart.UNDISPATCHED) { queue.results.first() }
                assertTrue(queue.submit(command))
                if (collision != null) {
                    val decision = prompt(collision)
                    assertTrue(queue.resolve(decision, null))
                }
                result.await()
            }
        }

    private suspend fun current(file: File): Entry {
        assertArrayEquals(payload, file.readBytes())
        val row = index.search("ext:txt", Sort.NEWEST, 2).single()
        val facts = requireNotNull(Boundaries.stat(file))
        assertEquals(row, index.get(file.path))
        assertTrue(row.id > 0 && !row.pending && row.identity.isNotBlank())
        assertEquals(file.path, row.path)
        assertEquals(primary.path, row.root)
        assertEquals(facts.identity, row.identity)
        assertEquals(facts.bytes, row.size)
        assertEquals(facts.modified, row.modified)
        return row
    }

    private suspend fun queued(
        samples: Samples, label: String, operation: Op, item: Entry, name: String = "", destination: File? = null
    ): OpResult {
        val command = Command.Files(operation, listOf(item), name, destination)
        val result = samples.measure("queue_$label") { submit(command) }
        assertFalse(result.message, result.failed)
        assertEquals("${command.title} 完成", result.message)
        val task = queue.rows.value.first()
        assertFalse(task.running)
        assertEquals(result.message, task.status)
        return result
    }

    private fun otherName(file: File) = if (file.name == "原稿.txt") "定稿.txt" else "原稿.txt"

    private suspend fun indexedCycle(samples: Samples, source: File, destination: File, scanner: Scanner): File {
        val first = current(source)
        val renamed = File(source.parentFile, otherName(source))
        val moved = File(destination, renamed.name)
        queued(samples, "rename", Op.RENAME, first, renamed.name)
        assertNull(index.get(source.path))
        assertFalse(source.exists())
        val middle = current(renamed)
        assertEquals(first.id, middle.id)
        queued(samples, "move", Op.CUT, middle, destination = destination)
        assertNull(index.get(renamed.path))
        assertFalse(renamed.exists())
        val last = current(moved)
        assertEquals(first.id, last.id)
        val receipt = queued(samples, "trash", Op.TRASH, last).recover.single()
        assertEquals(moved.path, receipt.evidence)
        assertEquals(receipt.path, receipt.identity)
        assertFalse(moved.exists())
        assertNull(index.get(moved.path))
        assertTrue(index.search("ext:txt", Sort.NEWEST, 2).isEmpty())
        queued(samples, "restore", Op.RESTORE, receipt)
        assertArrayEquals(payload, moved.readBytes())
        // A restore publishes a file, then the parent needs a fresh observation.
        // Explicitly inject a closed-file event. Do not measure background delivery as part of queue time.
        val request = Request(directories = setOf(destination), closed = setOf(moved.path), shallow = true)
        val scan = samples.measure("restore_parent") {
            scanner.scan(Volumes.list(app), request, {}, {})
        }
        assertEquals(1, scan.directoriesEnumerated)
        assertEquals(1L, scan.entriesEnumerated)
        assertTrue(scan.retry.isEmpty())
        assertEquals(last.identity, current(moved).identity)
        return moved
    }

    private suspend fun directCycle(samples: Samples, client: FileOps, source: File, destination: File): File {
        val renamed = samples.measure("direct_rename") { client.rename(source, otherName(source)) }
        assertFalse(source.exists())
        assertArrayEquals(payload, renamed.readBytes())
        val moved = samples.measure("direct_move") { client.move(renamed, destination) }
        assertFalse(renamed.exists())
        assertArrayEquals(payload, moved.readBytes())
        val receipt = samples.measure("direct_trash") { client.trash(moved) }
        assertFalse(moved.exists())
        assertTrue(receipt.receiptPairIntact)
        val restored = samples.measure("direct_restore") { client.restore(receipt.id) }
        assertEquals(moved, restored)
        assertArrayEquals(payload, restored.readBytes())
        return restored
    }

    private suspend fun faults(source: File) {
        val original = current(source)
        val occupied = File(source.parentFile, "冲突.txt").apply { writeText("do not overwrite") }
        submit(Command.Files(Op.RENAME, listOf(original), occupied.name), collision = occupied.name)
        assertEquals("已停止", queue.rows.value.first().status)
        assertEquals("do not overwrite", occupied.readText())
        assertEquals(original, current(source))
        Files.move(occupied.toPath(), temp.root.toPath().resolve("conflict-control"))
        val held = temp.root.toPath().resolve("original-control")
        Files.move(source.toPath(), held)
        val replacement = ByteArray(payload.size) { 41 }
        source.writeBytes(replacement)
        assertTrue(source.setLastModified(original.modified))
        val facts = requireNotNull(Boundaries.stat(source))
        assertEquals(original.modified, facts.modified)
        assertEquals(original.size, facts.bytes)
        assertNotEquals(original.identity, facts.identity)
        val failure = submit(Command.Files(Op.TRASH, listOf(original)))
        assertTrue(failure.failed)
        assertEquals("文件已被替换或修改，请重新选择", failure.message)
        assertTrue(failure.recover.isEmpty())
        assertArrayEquals(replacement, source.readBytes())
        assertArrayEquals(payload, Files.readAllBytes(held))
        Files.move(source.toPath(), temp.root.toPath().resolve("replacement-control"))
        Files.move(held, source.toPath())
        assertEquals(original, current(source))
        println("WF_IDX_FAULT n=50000 stopped_collision=1 rejected_replacement=1 preserved_both=1")
    }

    private fun footprint(n: Int, inserted: Int, writeNs: Long) {
        val path = app.getDatabasePath("wangfind.db")
        assertTrue(path.length() > 0)
        val heap = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
        val status = File("/proc/self/status")
        val rss = if (!status.canRead()) -1L else status.useLines { lines ->
            lines.firstOrNull { it.startsWith("VmRSS:") }?.substringAfter(':')?.trim()
                ?.substringBefore(' ')?.toLongOrNull() ?: -1L
        }
        println("WF_IDX_SIZE n=$n generated_added=$inserted write_ns=$writeNs main_bytes=${path.length()} " +
            "wal_bytes=${File(path.path + "-wal").length()} shm_bytes=${File(path.path + "-shm").length()} " +
            "heap_bytes=$heap rss_kib=$rss")
    }

    @Test fun cumulativeCorpusWithLiveQueueAndPhysicalControl() = runBlocking<Unit> {
        // Isolate device media publication from this test of the local index and mutation queue.
        assertTrue(File(primary, ".nomedia").createNewFile())
        val directRoot = temp.newFolder("direct").canonicalFile
        val client = FileOps(listOf(directRoot), temp.newFolder("recovery").canonicalFile)
        fun folders(root: File) = listOf("left", "right").map { File(root, it).apply { assertTrue(mkdir()) } }
        val primaryDirs = folders(primary)
        val directDirs = folders(directRoot)
        ListingFileIdentity.root = primary
        ListingFileIdentity.childrenOf = primaryDirs.toSet()
        try {
            DirectoryBook(app, "ops-bench.db").use { book ->
                val scanner = Scanner(index, book, MediaCatalog(app), app.options) { Volumes.granted(app) }
                var live = File(primaryDirs.first(), "原稿.txt").apply { writeBytes(payload) }
                var direct = File(directDirs.first(), live.name).apply { writeBytes(payload) }
                val batch = index.begin(primary.path, full = true)
                index.upsert(batch, listOf(entry(live).copy(root = primary.path, ext = "txt", mime = "text/plain")))
                index.finish(batch, true)
                var generated = 0
                for (n in listOf(100, 1_000, 10_000, 50_000, 100_000)) {
                    val duration = grow(generated, n - 1)
                    assertEquals(n.toLong(), index.stats().count)
                    val samples = Samples(n)
                    pages(samples)
                    repeat(repeats) {
                        val next = primaryDirs.single { it != live.parentFile }
                        val directNext = directDirs.single { it != direct.parentFile }
                        withContext(Dispatchers.IO) {
                            direct = directCycle(samples, client, direct, directNext)
                            live = indexedCycle(samples, live, next, scanner)
                        }
                    }
                    if (n == 50_000) faults(live)
                    assertEquals(n.toLong(), index.stats().count)
                    assertTrue(client.listTrash().isEmpty())
                    assertEquals(live.name, direct.name)
                    samples.report(repeats)
                    footprint(n, n - 1 - generated, duration)
                    generated = n - 1
                }
            }
        } finally {
            ListingFileIdentity.childrenOf = emptySet()
            ListingFileIdentity.root = null
        }
    }
}
