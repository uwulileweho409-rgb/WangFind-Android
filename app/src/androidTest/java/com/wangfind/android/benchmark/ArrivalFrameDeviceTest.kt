package com.wangfind.android.benchmark

import android.content.ContentValues
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.wangfind.android.MainActivity
import com.wangfind.android.MainModel
import com.wangfind.android.WangFind
import com.wangfind.android.model.Page
import com.wangfind.android.model.Sort
import com.wangfind.android.storage.Boundaries
import com.wangfind.android.storage.Facts
import com.wangfind.android.storage.Volume
import com.wangfind.android.storage.Volumes
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.FileTime
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Explicit, standalone run on a fresh CI emulator. No production measurement hooks. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 31, maxSdkVersion = 31)
class ArrivalFrameDeviceTest {
    @Test fun publishedPdfsReachTheForegroundHomeFrame() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("wfArrivalFrame") == "true")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as WangFind
        val volume = requireBlankDiscoveryVolume(app)
        check(listOf("wangfind.db", "discovery.db").none { app.getDatabasePath(it).exists() })
        runBlocking(Dispatchers.IO) { Fixture(app, volume).measure() }
    }

    private class Fixture(private val app: WangFind, private val volume: Volume) {
        private val token = UUID.randomUUID().toString()
        private val download = File(volume.dir, Environment.DIRECTORY_DOWNLOADS)
        private val suite = File(download, "WfArrival-$token")
        private val deep = File(suite, "provider/deep")
        private val resolver = app.contentResolver
        private val created = linkedMapOf<File, Facts>()
        private val inserted = linkedMapOf<Uri, File>()
        private val payload = pdf()
        private lateinit var activity: MainActivity
        private lateinit var model: MainModel
        private var failures = 0

        private fun pdf(): ByteArray {
            val document = PdfDocument()
            try {
                val page = document.startPage(PdfDocument.PageInfo.Builder(300, 420, 1).create())
                page.canvas.drawText("Synthetic PDF " + token.take(8), 40f, 100f, Paint().apply { textSize = 18f })
                document.finishPage(page)
                return ByteArrayOutputStream().also { document.writeTo(it) }.toByteArray()
            } finally {
                document.close()
            }
        }

        suspend fun measure() {
            var primary: Throwable? = null
            try {
                withTimeout(720_000L) {
                    check(Boundaries.checked(download, listOf(volume)).isDirectory)
                    for (dir in listOf(suite, checkNotNull(deep.parentFile), deep)) {
                        if (dir != suite) verify(checkNotNull(dir.parentFile))
                        Files.createDirectory(dir.toPath())
                        created[dir] = stat(dir)
                    }
                    report("kind=environment sdk=31 rounds=21 warmups=0 payload_bytes=${payload.size} " +
                        "activity=MainActivity frame=hardware_commit")
                    ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                        scenario.onActivity {
                            activity = it
                            model = ViewModelProvider(it)[MainModel::class.java]
                        }
                        withTimeout(30_000L) {
                            app.sync.revision.first {
                                it > 0 && app.sync.progress.value == null &&
                                    app.sync.roots.value == listOf(volume) && app.index.isReady(volume.root)
                            }
                            model.state.first { it.page == Page.HOME && it.granted && !it.loading &&
                                it.error == null && it.scan == null }
                        }
                        series("media")
                        series("writer_scan")
                    }
                    check(failures == 0) { "Incomplete home frame series" }
                }
            } catch (failure: Throwable) {
                primary = failure
                throw failure
            } finally {
                try {
                    clean()
                } catch (cleanup: Throwable) {
                    val earlier = primary ?: throw cleanup
                    earlier.addSuppressed(cleanup)
                }
            }
        }

        private suspend fun series(channel: String) {
            val samples = mutableListOf<Long>()
            val media = channel == "media"
            for (round in 1..21) {
                check(Volumes.granted(app) && Volumes.list(app).single() == volume)
                val parent = if (media) deep else suite
                verify(parent)
                val file = File(parent, "${channel.first()}$round-${token.take(6)}.pdf")
                check(Files.notExists(file.toPath(), NOFOLLOW_LINKS))
                val probe = ArrivalFrameProbe(activity, model, file, payload.size.toLong())
                try {
                    withContext(Dispatchers.Main.immediate) { probe.attach() }
                    val publication = if (media) publish(file, probe, round) else write(file, probe, round)
                    val frame = probe.await()
                    check(!pending(publication.uri, file))
                    val row = checkNotNull(app.index.get(file.path))
                    check(!row.pending && !row.hidden && !row.baseline && row.size == payload.size.toLong())
                    if (media) verifyPayload(file) else {
                        verify(file)
                        check(row.modified == created.getValue(file).modified &&
                            row.seen - row.modified >= 7 * 86_400_000L)
                    }
                    val ns = frame.commit - frame.start
                    check(publication.sent in frame.start..frame.commit && publication.done >= publication.sent)
                    samples.add(ns)
                    report("kind=sample channel=$channel round=$round ns=$ns " +
                        "state_ns=${frame.ready - frame.start} predraw_ns=${frame.preDraw - frame.start} " +
                        "published_ns=${publication.done - frame.start} " +
                        "request_ns=${publication.sent - frame.start} " +
                        "request_to_commit_ns=${frame.commit - publication.sent}")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    failures++
                    val site = error.stackTrace.firstOrNull { it.fileName?.startsWith("ArrivalFrame") == true }
                    report("kind=failure channel=$channel round=$round error=${error.javaClass.simpleName} " +
                        "site=${site?.fileName} line=${site?.lineNumber} ${probe.diagnostics()}")
                } finally {
                    withContext(NonCancellable + Dispatchers.Main.immediate) { probe.detach() }
                }
            }
            if (samples.size != 21) {
                report("kind=incomplete channel=$channel n=${samples.size} attempted=21")
                return
            }
            samples.sort()
            fun ms(value: Long) = String.format(Locale.ROOT, "%.3f", value / 1_000_000.0)
            report("kind=summary channel=$channel n=21 p50_ms=${ms(samples[10])} p95_ms=${ms(samples[19])} " +
                "max_ms=${ms(samples[20])} within_3s=${samples.count { it < 3_000_000_000L }} " +
                "p95_pass=${samples[19] < 3_000_000_000L}")
        }

        private data class Publication(val uri: Uri, val sent: Long, val done: Long)

        private suspend fun publish(file: File, probe: ArrivalFrameProbe, round: Int): Publication {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.RELATIVE_PATH, relative(file))
                put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/pdf")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = checkNotNull(resolver.insert(MediaStore.Downloads.getContentUri(volume.mediaName), values))
            check(inserted.put(uri, file) == null)
            check(pending(uri, file))
            checkNotNull(resolver.openOutputStream(uri, "w")).use { it.write(payload) }
            if (round == 1) delay(2100)
            check(pending(uri, file))
            checkNotNull(resolver.openInputStream(uri)).use { verifyBytes(it) }
            check(model.state.value.items.none { it.path == file.path })
            check(app.index.search(file.name, Sort.NEWEST, 8, inbox = true).isEmpty())
            if (round == 1) report("kind=check case=pending hidden=true held_ms=2100")
            val ready = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            probe.begin()
            val sent = clockNs()
            check(resolver.update(uri, ready, null, null) == 1)
            return Publication(uri, sent, clockNs())
        }

        /** Only the synthetic producer may notify MediaStore of its completed, verified PDF. */
        private suspend fun write(file: File, probe: ArrivalFrameProbe, round: Int): Publication {
            val path = file.toPath()
            val key = FileChannel.open(path, CREATE_NEW, WRITE, NOFOLLOW_LINKS).use { channel ->
                val original = stat(file)
                check(!original.directory)
                val buffer = ByteBuffer.wrap(payload)
                while (buffer.hasRemaining()) check(channel.write(buffer) > 0)
                channel.force(true)
                probe.begin()
                original.identity
            }
            val closed = stat(file)
            check(closed.identity == key && closed.bytes == payload.size.toLong())
            val oldTime = 1_577_836_800_000L + round * 1000L
            Files.setAttribute(path, "basic:lastModifiedTime", FileTime.fromMillis(oldTime), NOFOLLOW_LINKS)
            created[file] = closed.copy(modified = oldTime)
            verify(file)
            val result = CompletableDeferred<Pair<Uri?, Long>>()
            val sent = clockNs()
            MediaScannerConnection.scanFile(app, arrayOf(file.path), arrayOf("application/pdf")) { name, uri ->
                result.complete(uri?.takeIf { name == file.path } to clockNs())
            }
            val (uri, done) = checkNotNull(withTimeoutOrNull(12_000L) { result.await() })
            return Publication(checkNotNull(uri), sent, done)
        }

        private fun relative(file: File): String {
            val parent = checkNotNull(file.parentFile)
            check(parent == deep || parent == suite)
            return parent.relativeTo(volume.dir).invariantSeparatorsPath + "/"
        }

        private fun pending(uri: Uri, file: File): Boolean {
            check(uri.scheme == "content" && uri.authority == MediaStore.AUTHORITY)
            val columns = arrayOf(MediaStore.MediaColumns.IS_PENDING, MediaStore.MediaColumns.IS_TRASHED,
                MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH,
                MediaStore.MediaColumns.OWNER_PACKAGE_NAME)
            val args = Bundle().apply {
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
                putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
            }
            return checkNotNull(resolver.query(uri, columns, args, null)).use { cursor ->
                check(cursor.count == 1 && cursor.moveToFirst())
                check(!cursor.isNull(0) && !cursor.isNull(1) && cursor.getInt(1) == 0)
                check(cursor.getString(3) == relative(file))
                if (uri in inserted) check(inserted[uri] == file && cursor.getString(4) == app.packageName)
                check(cursor.getInt(0) in 0..1)
                val pending = cursor.getInt(0) == 1
                val name = cursor.getString(2)
                check(name == file.name || pending && name.startsWith(".pending-") && name.endsWith("-" + file.name))
                pending
            }
        }

        private fun stat(file: File): Facts {
            check(Boundaries.within(file.path, suite.path))
            val facts = checkNotNull(Boundaries.stat(Boundaries.checked(file, listOf(volume), allowRoot = false)))
            check(facts.identity.isNotBlank())
            return facts
        }

        private fun verify(file: File) {
            val before = created.getValue(file)
            check(Volumes.granted(app))
            val now = stat(file)
            check(now.directory == before.directory && now.identity == before.identity)
            if (!now.directory) {
                check(now == before)
                verifyPayload(file)
                check(stat(file) == before)
            }
        }

        private fun verifyPayload(file: File) {
            check(stat(file).bytes == payload.size.toLong())
            Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).use { verifyBytes(it) }
        }

        private fun verifyBytes(input: InputStream) {
            val buffered = input.buffered()
            for (byte in payload) check(buffered.read() == (byte.toInt() and 255))
            check(buffered.read() == -1)
        }

        private fun clean() {
            var errors = 0
            fun attempt(block: () -> Unit) {
                try {
                    check(Volumes.granted(app) && Volumes.list(app).single() == volume)
                    block()
                } catch (_: Exception) {
                    errors++
                }
            }
            for ((uri, file) in inserted) attempt {
                verify(deep)
                pending(uri, file)
                checkNotNull(resolver.openInputStream(uri)).use { verifyBytes(it) }
                check(resolver.delete(uri, null, null) == 1)
            }
            for (file in created.keys.toList().asReversed()) attempt {
                verify(file)
                Files.delete(file.toPath())
            }
            report("kind=cleanup errors=$errors")
            check(errors == 0)
        }

        private fun report(message: String) {
            InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
                putString("stream", "WF_ARRIVAL $message\n")
            })
        }
    }
}
