package com.wangfind.android.benchmark

import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.test.filters.SdkSuppress
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wangfind.android.index.FileIndex
import com.wangfind.android.index.IndexDatabase
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Sort
import com.wangfind.android.storage.Boundaries
import com.wangfind.android.storage.FileFacts
import com.wangfind.android.storage.MediaCatalog
import com.wangfind.android.storage.SyncEngine
import com.wangfind.android.storage.UserOptions
import com.wangfind.android.storage.Volume
import com.wangfind.android.storage.Volumes
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Explicit opt-in, API 31 disposable AVD only. Never start the normal app scanner. */
@RunWith(AndroidJUnit4::class)
class DiscoveryDeviceTest {
    @SdkSuppress(minSdkVersion = 31, maxSdkVersion = 31)
    @Test fun foregroundDiscovery() {
        assumeTrue("Enable with -e wfDiscovery true",
            InstrumentationRegistry.getArguments().getString("wfDiscovery") == "true")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val volume = requireBlankDiscoveryVolume(app)
        val option = InstrumentationRegistry.getArguments().getString("wfPublishOwn")
        require(option == null || option == "true" || option == "false")
        ActivityScenario.launch(ComponentActivity::class.java).use {
            runBlocking(Dispatchers.IO) { Fixture(app, volume, option == "true").measure() }
        }
    }

    private class IsolatedContext(base: Context, token: String) : ContextWrapper(base) {
        val book = "wf-book-$token.db"
        val db = "wf-index-$token.db"
        val prefs = "wf-prefs-$token"

        override fun getDatabasePath(name: String): File =
            baseContext.getDatabasePath(if (name == "discovery.db") book else name)

        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            baseContext.getSharedPreferences(if (name == "wangfind") prefs else name, mode)
    }

    private data class Sample(
        val ns: Long, val heap: Long, val native: Long, val pss: Long,
        val callbackNs: Long, val closeToVisibleNs: Long
    )
    private data class Publication(
        val file: File, val sent: Long, val done: CompletableDeferred<Pair<Long, Uri?>>
    )
    private data class Arrival(val row: Entry, val ns: Long, val revisions: Int)

    @SdkSuppress(minSdkVersion = 31, maxSdkVersion = 31)
    private class Fixture(val app: Context, val volume: Volume, val publishOwn: Boolean) {
        val token = UUID.randomUUID().toString()
        val context = IsolatedContext(app, token).also {
            check(!it.getDatabasePath(it.db).exists() && !it.getDatabasePath(it.book).exists())
        }
        val index = FileIndex(context, context.db)
        val process = SupervisorJob()
        val options = UserOptions(context).apply {
            // Exclude factory-installed app media, including the Gmail notification sound.
            ignored = listOf(File(volume.dir, "Android/media").path)
        }
        val sync = SyncEngine(context, CoroutineScope(process + Dispatchers.IO), index, options)
        val pump = process.children.single()
        val resolver = app.contentResolver
        val downloads = File(volume.dir, Environment.DIRECTORY_DOWNLOADS)
        val suite = File(downloads, "WfDiscovery-$token")
        val media = File(suite, "provider/deep")
        val relative = media.relativeTo(volume.dir).invariantSeparatorsPath + "/"
        val created = mutableListOf<File>()
        val published = linkedMapOf<Uri, File>()
        val payload = ByteArray(1024) { ('a'.code + it % 26).toByte() }
        val failures = mutableListOf<String>()
        val suffix = token.take(8)

        suspend fun measure() {
            var primary: Throwable? = null
            try {
                withTimeout(720_000) {
                    setup()
                    stage("baseline") { baseline() }
                    stage("temporary") { temporary() }
                    series("media", true)
                    series(if (publishOwn) "writer_scan" else "directory", false)
                    stage("offline") { offline() }
                    report("kind=finish failures=${failures.size} index_bytes=${bytes(context.db)} " +
                        "book_bytes=${bytes(context.book)} pss_kib=${Debug.getPss()}")
                    check(failures.isEmpty()) { "Failed discovery stages: $failures" }
                }
            } catch (error: Throwable) {
                primary = error
                throw error
            } finally {
                withContext(NonCancellable) {
                    try {
                        clean()
                    } catch (error: Throwable) {
                        val earlier = primary
                        if (earlier == null) throw error
                        earlier.addSuppressed(error)
                    }
                }
            }
        }

        private suspend fun stage(label: String, test: suspend () -> Unit) {
            try {
                test()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!Volumes.granted(app)) throw error
                failures.add(label)
                report("kind=failure case=$label error=${error.javaClass.simpleName} " +
                    "line=${error.stackTrace.firstOrNull { it.fileName == "DiscoveryDeviceTest.kt" }?.lineNumber}")
            }
        }

        private suspend fun setup() {
            check(Boundaries.checked(downloads, listOf(volume)).isDirectory)
            for (folder in listOf(suite, checkNotNull(media.parentFile), media)) {
                Files.createDirectory(folder.toPath())
                created.add(folder)
            }
            report("kind=environment sdk=${Build.VERSION.SDK_INT} model=${Build.MODEL.replace(' ', '_')} " +
                "hardware=${Build.HARDWARE} product=${Build.PRODUCT} abi=${Build.SUPPORTED_ABIS.first()} " +
                "cpus=${Runtime.getRuntime().availableProcessors()} pss_kib=${Debug.getPss()} " +
                "rounds=21 payload_bytes=${payload.size} warmups=0 publish_own=$publishOwn")
            write(seed(), old = true)
            writerScan(seed())?.let { verify(it) }
            delay(1800)
            val start = tick()
            sync.foreground(true)
            check(withTimeoutOrNull(30_000) {
                sync.revision.first {
                    it > 0 && sync.progress.value == null && sync.roots.value == listOf(volume) &&
                        index.isReady(volume.root)
                }
            } != null) { "No complete baseline within 30s" }
            val ready = tick() - start
            check(context.getDatabasePath(context.book).isFile)
            IndexDatabase(app, context.db).use { helper ->
                val sqlite = helper.readableDatabase.rawQuery("SELECT sqlite_version()", null).use {
                    check(it.moveToFirst())
                    it.getString(0)
                }
                report("kind=ready ns=$ready sqlite=$sqlite fts4=${helper.fts} " +
                    "index_bytes=${bytes(context.db)} book_bytes=${bytes(context.book)}")
            }
        }

        private fun seed() = File(suite, "base-$suffix.txt")

        /** Measure from immediately before close. CREATE_NEW prevents replacement on collision. */
        private fun write(file: File, old: Boolean = false): Long {
            check(file.parentFile == suite)
            val start = Files.newOutputStream(file.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use {
                created.add(file)
                it.write(payload)
                tick()
            }
            if (old) {
                val stamp = System.currentTimeMillis() - 8 * DAY
                check(file.setLastModified(stamp) && kotlin.math.abs(file.lastModified() - stamp) < 2000)
            }
            return start
        }

        private suspend fun baseline() {
            val found = visible(seed(), tick(), "baseline").row
            check(found.baseline && found.seen - found.modified >= 7 * DAY)
            if (found.added == 0L) check(found.eventTime == found.modified)
            check(index.search(seed().nameWithoutExtension, Sort.NEWEST, 8).any { it.path == seed().path })
            report("kind=check case=baseline historical=true system_added=${found.added > 0}")
        }

        private suspend fun temporary() {
            val file = File(suite, "partial-$suffix.txt.crdownload")
            write(file)
            val observed = withTimeoutOrNull(12_000) {
                sync.revision.first { index.get(file.path) != null }
            }
            if (observed == null) diagnose(file, "temporary", 0)
            val before = checkNotNull(index.get(file.path))
            check(before.pending)
            delay(2000)
            check(index.get(file.path)?.pending == true && lookup(file) == null)
            val target = File(suite, file.nameWithoutExtension)
            val start = tick()
            Files.move(file.toPath(), target.toPath())
            created.add(target)
            val publication = writerScan(target)
            val done = visible(target, start, "rename")
            publication?.let { verify(it) }
            check(!done.row.baseline && done.row.seen > 0)
            if (before.identity.isNotEmpty() && before.identity == done.row.identity) {
                check(done.row.seen == before.seen)
            }
            report("kind=check case=temporary hidden_while_partial=true publish_ns=${done.ns}")
        }

        private suspend fun offline() {
            stopWatches()
            val file = File(suite, "offline-$suffix.txt")
            write(file, old = true)
            writerScan(file)?.let { verify(it) }
            delay(900)
            check(index.get(file.path) == null)
            val start = tick()
            sync.foreground(true)
            val seen = visible(file, start, "offline")
            check(!seen.row.baseline && seen.row.seen - seen.row.modified >= 7 * DAY)
            check(seen.row.eventTime > seen.row.modified)
            report("kind=check case=offline ns=${seen.ns} system_added=${seen.row.added > 0}")
        }

        /**
         * Optional producer action. Only this synthetic writer knows that these bytes are final.
         * The production observer never asks MediaStore to publish another app's pending file.
         */
        private fun writerScan(file: File): Publication? {
            if (!publishOwn) return null
            check(file in created && file.parentFile == suite && file.extension == "txt")
            check(!FileFacts.temporary(file.name) && !file.name.startsWith('.'))
            check(Boundaries.checked(file, listOf(volume), allowRoot = false).isFile)
            check(file.length() == payload.size.toLong())
            Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS).buffered().use { input ->
                for (byte in payload) check(input.read() == byte.toInt())
                check(input.read() == -1)
            }
            val done = CompletableDeferred<Pair<Long, Uri?>>()
            val paths = arrayOf(file.path)
            val types = arrayOf("text/plain")
            val sent = tick()
            MediaScannerConnection.scanFile(app, paths, types) { path, uri ->
                done.complete((tick() - sent) to uri?.takeIf { path == file.path })
            }
            return Publication(file, sent, done)
        }

        private suspend fun verify(signal: Publication): Long {
            val (elapsed, result) = checkNotNull(withTimeoutOrNull(12_000) { signal.done.await() })
            val uri = checkNotNull(result)
            check(uri.authority == MediaStore.AUTHORITY && !pending(uri, signal.file))
            return elapsed
        }

        private suspend fun publish(file: File, first: Boolean): Long {
            val collection = MediaStore.Downloads.getContentUri(volume.mediaName)
            val metadata = ContentValues().apply {
                put(MediaStore.MediaColumns.RELATIVE_PATH, relative)
                put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = checkNotNull(resolver.insert(collection, metadata))
            check(published.put(uri, file) == null)
            checkNotNull(resolver.openOutputStream(uri, "w")).use { it.write(payload) }
            if (first) delay(2000)
            check(pending(uri, file))
            check(index.search(file.name, Sort.NEWEST, 8, inbox = true).isEmpty())
            val ready = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            val start = tick()
            check(resolver.update(uri, ready, null, null) == 1)
            return start
        }

        /** Refuse to act on a URI which no longer identifies this run's private fixture. */
        private fun pending(uri: Uri, file: File): Boolean {
            val projection = arrayOf(MediaStore.MediaColumns.IS_PENDING, MediaStore.MediaColumns.RELATIVE_PATH,
                MediaStore.MediaColumns.DISPLAY_NAME)
            val args = Bundle().apply {
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            }
            return checkNotNull(resolver.query(uri, projection, args, null)).use { c ->
                val parent = checkNotNull(file.parentFile)
                check(parent == media || parent == suite)
                val expected = parent.relativeTo(volume.dir).invariantSeparatorsPath + "/"
                check(c.count == 1 && c.moveToFirst() && !c.isNull(0) && c.getString(1) == expected)
                val name = c.getString(2)
                check(name == file.name || (name.startsWith(".pending-") && name.endsWith("-" + file.name)))
                c.getInt(0) == 1
            }
        }

        private suspend fun series(channel: String, viaMedia: Boolean) {
            val samples = ArrayList<Sample>(21)
            for (round in 1..21) stage("$channel-$round") {
                val dir = if (viaMedia) media else suite
                val file = File(dir, "$channel-$round-$suffix.txt")
                val ready = if (viaMedia) publish(file, round == 1) else write(file)
                val signal = if (viaMedia) null else writerScan(file)
                val start = signal?.sent ?: ready
                val found = visible(file, start, "$channel-$round")
                val callback = signal?.let { verify(it) } ?: 0L
                check(!found.row.baseline && found.row.seen > 0 && file.length() == payload.size.toLong())
                if (viaMedia) check(!pending(published.keys.last(), file))
                val runtime = Runtime.getRuntime()
                val sample = Sample(found.ns, (runtime.totalMemory() - runtime.freeMemory()) / 1024,
                    Debug.getNativeHeapAllocatedSize() / 1024, Debug.getPss(), callback, found.ns + (start - ready))
                samples.add(sample)
                val extra = if (signal == null) "" else
                    "callback_ns=$callback close_to_visible_ns=${sample.closeToVisibleNs} "
                report("kind=sample channel=$channel round=$round ns=${sample.ns} revisions=${found.revisions} " +
                    "jvm_kib=${sample.heap} native_kib=${sample.native} pss_kib=${sample.pss} " +
                    extra + "system_added=${found.row.added > 0}")
            }
            if (samples.size != 21) {
                report("kind=incomplete channel=$channel attempted=21 n=${samples.size} " +
                    "failures=${21 - samples.size} p50_ms=NA p95_ms=NA")
                return
            }
            fun p(percent: Int, value: (Sample) -> Long) =
                samples.map(value).sorted()[(samples.size * percent + 99) / 100 - 1]
            fun ms(ns: Long) = String.format(Locale.ROOT, "%.3f", ns / 1_000_000.0)
            fun memory(name: String, value: (Sample) -> Long) =
                "${name}_p50_kib=${p(50, value)} ${name}_p95_kib=${p(95, value)} ${name}_max_kib=${p(100, value)}"
            if (publishOwn && !viaMedia) {
                report("kind=writer_summary n=${samples.size} callback_p50_ms=${ms(p(50) { it.callbackNs })} " +
                    "callback_p95_ms=${ms(p(95) { it.callbackNs })} " +
                    "close_to_visible_p50_ms=${ms(p(50) { it.closeToVisibleNs })} " +
                    "close_to_visible_p95_ms=${ms(p(95) { it.closeToVisibleNs })}")
            }
            report("kind=summary channel=$channel n=${samples.size} p50_ms=${ms(p(50) { it.ns })} " +
                "p95_ms=${ms(p(95) { it.ns })} target_ms=3000 p95_pass=${p(95) { it.ns } <= 3_000_000_000L} " +
                "within_3s=${samples.count { it.ns <= 3_000_000_000L }} " +
                "${memory("jvm") { it.heap }} ${memory("native") { it.native }} ${memory("pss") { it.pss }} " +
                "index_bytes=${bytes(context.db)} book_bytes=${bytes(context.book)}")
        }

        private suspend fun lookup(file: File): Entry? =
            index.search(file.name, Sort.NEWEST, 8, inbox = true).singleOrNull { it.path == file.path }

        /** StateFlow delivers the current revision immediately, including a commit during close/update. */
        private suspend fun visible(file: File, start: Long, label: String): Arrival {
            var result: Arrival? = null
            var count = 0
            withTimeoutOrNull(12_000) {
                sync.revision.first {
                    count++
                    val row = lookup(file) ?: return@first false
                    if (row.size != payload.size.toLong() || row.pending || row.hidden) return@first false
                    result = Arrival(row, tick() - start, count)
                    true
                }
            }
            if (result == null) diagnose(file, label, count)
            return checkNotNull(result) { "No confirmed inbox row within 12s" }
        }

        private suspend fun diagnose(file: File, label: String, revisions: Int) {
            val row = index.get(file.path)
            val actual = runCatching { Boundaries.stat(file) }.getOrNull()
            delay(350)
            val again = runCatching { Boundaries.stat(file) }.getOrNull()
            val evidence = MediaCatalog(context).snapshot(volume, checkNotNull(file.parentFile))
                .lifecycle[file.name]
            val code = IndexDatabase(app, context.db).use { helper ->
                helper.readableDatabase.rawQuery("SELECT pending FROM files WHERE path=?", arrayOf(file.path)).use {
                    if (it.moveToFirst()) it.getInt(0) else -1
                }
            }
            report("kind=timeout case=$label timeout_ms=12000 revisions=$revisions exists=${actual != null} " +
                "row=${row != null} pending_code=$code hidden=${row?.hidden} baseline=${row?.baseline} " +
                "same_identity=${row != null && row.identity == actual?.identity} " +
                "same_mtime=${row != null && row.modified == actual?.modified} " +
                "same_size=${row != null && row.size == actual?.bytes} " +
                "stable_after_350ms=${actual != null && actual == again} " +
                "writing=${evidence?.writing} trashed=${evidence?.trashed}")
        }

        private suspend fun stopWatches() {
            sync.foreground(false)
            withTimeout(8000) {
                // Wait for asynchronous unregister and any already queued, finite reconciliation.
                process.children.filter { it !== pump }.toList().joinAll()
                delay(550)
                pump.children.toList().joinAll()
            }
        }

        private suspend fun clean() {
            var errors = 0
            fun attempt(action: () -> Unit) {
                try { action() } catch (_: Exception) { errors++ }
            }
            try {
                stopWatches()
            } catch (_: Exception) {
                errors++
            } finally {
                process.cancelAndJoin()
                attempt { index.close() }
            }
            for ((uri, file) in published) attempt {
                pending(uri, file)
                check(resolver.delete(uri, null, null) == 1)
            }
            for (file in created.asReversed()) attempt {
                check(Boundaries.within(file.path, suite.path) && file.canonicalPath == file.path)
                Files.deleteIfExists(file.toPath())
            }
            for (name in listOf(context.db, context.book)) attempt {
                if (app.getDatabasePath(name).exists()) check(app.deleteDatabase(name))
            }
            attempt {
                check(app.getSharedPreferences(context.prefs, Context.MODE_PRIVATE).edit().clear().commit())
                app.deleteSharedPreferences(context.prefs)
            }
            report("kind=cleanup errors=$errors")
            check(errors == 0)
        }

        private fun bytes(name: String): Long = listOf("", "-wal", "-shm").sumOf {
            File(app.getDatabasePath(name).path + it).length()
        }

        private fun tick() = SystemClock.elapsedRealtimeNanos()

        private fun report(message: String) {
            InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
                putString("stream", "WF_DISCOVERY $message\n")
            })
        }

        private companion object {
            const val DAY = 86_400_000L
        }
    }
}
