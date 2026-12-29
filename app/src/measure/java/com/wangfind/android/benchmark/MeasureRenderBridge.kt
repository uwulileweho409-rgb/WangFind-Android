package com.wangfind.android.benchmark

import android.app.Activity
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import android.os.Debug
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.annotation.Keep
import com.wangfind.android.index.FileIndex
import com.wangfind.android.index.IndexDatabase
import com.wangfind.android.index.SearchQuery
import com.wangfind.android.model.Sort
import com.wangfind.android.index.syntheticIndexEntry
import com.wangfind.android.storage.DirectoryBook
import com.wangfind.android.storage.Volume
import java.io.Closeable
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlinx.coroutines.runBlocking

/**
 * The test APK calls only this small Java-compatible surface. The shared RenderHarness,
 * Compose code and index all live in the same R8 compilation as the rest of the app.
 */
@Keep
class MeasureRenderBridge(private val context: Context, args: Bundle, private val n: Int) : Closeable {
    init {
        require(listOf("wfRender", "wfMeasure", "wfDedicatedAvd").all { args.getString(it) == "true" })
        require(Build.VERSION.SDK_INT == 31 && Build.HARDWARE == "ranchu" &&
            Build.MODEL == "sdk_gphone64_x86_64" && "x86_64" in Build.SUPPORTED_ABIS &&
            Build.FINGERPRINT.startsWith("google/sdk_gphone64_x86_64/emulator64_x86_64"))
        check(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0)
        require(n in setOf(512, 10_000, 100_000, 500_000))
        require(context.filesDir.usableSpace > n * 2304L + 384L * 1024 * 1024)
    }

    private val name = "render-${UUID.randomUUID()}.db"
    private val bookName = "checkpoints-$name"
    private val created = ArrayList<Path>()
    private lateinit var index: FileIndex
    private lateinit var book: DirectoryBook
    private lateinit var indexed: Path
    private lateinit var live: Path
    private lateinit var volume: Volume
    private lateinit var harness: RenderHarness
    @Volatile private var current: RenderSample? = null

    fun prepare(repeats: Int): String {
        require(repeats in 1..100 && !::index.isInitialized)
        val file = context.getDatabasePath(name)
        index = FileIndex(context, name)
        book = DirectoryBook(context, bookName)
        val processBefore = Debug.getPss()
        val root = Files.createTempDirectory(context.filesDir.toPath(), "wf-render-").toRealPath()
        check(root.parent == context.filesDir.canonicalFile.toPath())
        created.add(root)
        indexed = Files.createDirectory(root.resolve("Download")).also { created.add(it) }
        live = Files.createDirectory(root.resolve("Live")).also { created.add(it) }
        repeat(128) { i ->
            val id = i.toString().padStart(6, '0')
            created.add(Files.createFile(live.resolve("Live_$id.txt")))
        }
        volume = Volume(root.toFile(), "合成存储", "external_primary")
        val start = tick()
        runBlocking {
            index.setRoots(setOf(volume.root))
            val scan = index.begin(volume.root, true)
            for (i in 0 until n step 192) {
                index.upsert(scan, List(minOf(n - i, 192)) { syntheticIndexEntry(volume.root, i + it) })
            }
            index.finishDirectory(scan, indexed.toString())
            index.finishDirectory(scan, volume.root)
            index.finish(scan, true)
            val dir = indexed.toFile()
            book.stage(volume.root, dir, dir.lastModified(), System.currentTimeMillis(), scan)
            book.commit(volume.root, scan)
            check(book.current(volume.root, dir, dir.lastModified()))
            check(index.stats().count == n.toLong())
            index.maintenance()
        }
        val buildMs = (tick() - start) / 1_000_000
        val dbBytes = listOf("", "-wal", "-shm").sumOf { File(file.path + it).length() }
        val engine = IndexDatabase(context, name).use { helper ->
            val version = helper.readableDatabase.rawQuery("SELECT sqlite_version()", null).use {
                check(it.moveToFirst())
                it.getString(0)
            }
            "sqlite=$version fts4=${helper.fts}"
        }
        return "kind=fixture n=$n model=${Build.MODEL} sdk=${Build.VERSION.SDK_INT} " +
            "hardware=${Build.HARDWARE} $engine warmups=2 repeats=$repeats page=72 " +
            "indexed_rows=$n live_rows=128 index_stats_ms=$buildMs db_bytes=$dbBytes " +
            "pre_fixture_pss_kib=$processBefore variant=measure probe=queued_v2"
    }

    fun attach(activity: Activity) {
        val owner = activity as ComponentActivity
        owner.enableEdgeToEdge()
        harness = RenderHarness(owner, index, volume, book)
        owner.setContent { harness.Content() }
    }

    fun startSearch(key: String, query: String) {
        check(current == null)
        val sample = RenderSample(key, query)
        current = sample
        harness.arm(sample)
        sample.started = tick()
    }

    fun folder(isLive: Boolean) {
        check(current == null)
        val sample = RenderSample(
            if (isLive) "live" else "indexed",
            folder = (if (isLive) live else indexed).toFile(), live = isLive
        )
        current = sample
        harness.folder(sample)
    }

    fun awaitSample(): Bundle {
        val sample = checkNotNull(current)
        val metrics = sample.awaitMetrics()
        check("commit" in metrics) { "Hardware frame commit required" }
        // Do not let a wrong first result be its own accessibility oracle.
        // The synthetic corpus is ordered by descending timestamp, except the
        // name-sorted directories. Check outside the recorded frame interval.
        val residue = when (sample.case) {
            "initials", "pinyin" -> 0
            "hanzi" -> 1
            "polyphone" -> 2
            "latin" -> 3
            "frequent", "live", "indexed" -> null
            else -> error("Unexpected render case")
        }
        val first = when (sample.case) {
            "live" -> "Live_000000"
            "indexed" -> "Document_000003"
            else -> {
                val i = if (residue == null) n - 1 else n - 1 - ((n - 1 - residue) % 128)
                syntheticIndexEntry(volume.root, i).name.substringBeforeLast('.')
            }
        }
        check(sample.rows == if (residue == null) 72 else minOf(72, n / 128))
        check(sample.firstStem == first) { "Unexpected first result for ${sample.case}" }
        current = null
        return Bundle().apply {
            putString("firstStem", sample.firstStem)
            putInt("rows", sample.rows)
            metrics.forEach { (key, value) -> putLong(key, value) }
        }
    }

    // Run after every UI series so these extra reads do not prime the render
    // benchmark. This is the real FileIndex engine, not a frame measurement.
    fun numericSearch(repeats: Int): Array<String> = runBlocking {
        check(current == null && repeats in 1..100)
        val hit = syntheticIndexEntry(volume.root, 131)
        val queries = listOf(hit.name.substringBeforeLast('.'), "Document_987654")
        check(queries.all { SearchQuery.parse(it).numericGrams })
        val timings = Array(2) { LongArray(repeats) }
        for (round in -2 until repeats) {
            repeat(2) { turn ->
                val kind = (round + turn) and 1
                val start = tick()
                val rows = index.search(queries[kind], Sort.NEWEST, 73)
                val duration = tick() - start
                if (kind == 0) check(rows.single().path == hit.path) else check(rows.isEmpty())
                if (round >= 0) timings[kind][round] = duration
            }
        }
        Array(2) { kind ->
            val series = timings[kind]
            check(series.all { it > 0 })
            val ordered = series.sorted()
            "n=$n hits=${1 - kind} warmups=2 samples=$repeats p50_ns=${ordered[(repeats - 1) / 2]} " +
                "p95_ns=${ordered[(95 * repeats - 1) / 100]} pss_kib=${Debug.getPss()} ns=${series.joinToString(",")}"
        }
    }

    override fun close() {
        try {
            try {
                if (::index.isInitialized) index.close()
                context.deleteDatabase(name)
            } finally {
                if (::book.isInitialized) book.close()
                context.deleteDatabase(bookName)
            }
        } finally {
            for (path in created.asReversed()) Files.deleteIfExists(path)
        }
    }
}
