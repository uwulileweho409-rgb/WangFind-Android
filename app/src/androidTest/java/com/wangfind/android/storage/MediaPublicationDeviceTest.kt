package com.wangfind.android.storage

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.wangfind.android.ops.FileOps
import com.wangfind.android.ops.matches
import com.wangfind.android.ops.stat
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Explicit opt-in. Use a disposable emulator without concurrent shared-storage tests. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 31, maxSdkVersion = 31)
class MediaPublicationDeviceTest {
    @Test fun localOperationsNotifyOnlyTheirCommittedFiles() {
        assumeTrue("Enable with -e wfMediaPublish true",
            InstrumentationRegistry.getArguments().getString("wfMediaPublish") == "true")
        check(Build.VERSION.SDK_INT == 31 && Build.HARDWARE in setOf("ranchu", "goldfish") &&
            Build.PRODUCT.contains("sdk") && Build.SUPPORTED_ABIS.contains("x86_64"))
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        check(Volumes.granted(app))
        val volume = Volumes.list(app).single()
        check(volume.mediaName == MediaStore.VOLUME_EXTERNAL_PRIMARY)
        runBlocking(Dispatchers.IO) { Fixture(app, volume).exercise() }
    }

    private class Fixture(private val app: Context, private val volume: Volume) {
        private val scopeJob = SupervisorJob()
        private val scope = CoroutineScope(Dispatchers.IO + scopeJob)
        private val roots = listOf(volume)
        private val download = File(volume.dir, Environment.DIRECTORY_DOWNLOADS)
        private val catalog = MediaCatalog(app)
        private val dispatch = Channel<List<String>>(Channel.UNLIMITED)
        private val callbacks = Channel<Pair<String, Boolean>>(Channel.UNLIMITED)
        private val observed = Channel<Set<File>>(Channel.UNLIMITED)
        private val owned = linkedMapOf<File, BasicFileAttributes>()
        private var oldRows = 0
        private var uriCount = 0
        private var verified = 0

        suspend fun exercise() {
            try {
                check(Boundaries.checked(download, roots).isDirectory)
                val suite = claim(Files.createDirectory(download.toPath().resolve(
                    "wf-publication-" + UUID.randomUUID())).toFile())
                val privateDir = claim(Files.createTempDirectory(app.cacheDir.toPath(), "publication-").toRealPath().toFile())
                // Constrain even the trash and staging paths to this run's own random subdirectory.
                val publisher = MediaPublisher(scope, { Volumes.list(app) },
                    PublicationPolicy(app.packageName, app.contentResolver::query),
                    { paths, finished ->
                        dispatch.trySend(paths)
                        MediaScannerConnection.scanFile(app, paths.toTypedArray(), null) { path, uri ->
                            if (path != null) {
                                callbacks.trySend(path to (uri != null))
                                finished(path)
                            }
                        }
                    }, settled = { observed.trySend(it) })
                val client = FileOps(listOf(suite), privateDir).onPublished { file, attrs ->
                    publisher.published(file, attrs, roots)
                }
                verify("create", client.create(suite, "empty.txt", false))
                val source = "synthetic".byteInputStream().use { client.importStream(it, suite, "input.txt") }
                verify("import", source)
                val renamed = client.rename(source, "report.txt")
                verify("rename", renamed, source)
                val archive = client.zip(listOf(renamed), suite, "bundle")
                verify("zip", archive)
                val extracted = claim(client.unzip(archive, suite, "unpacked"))
                val child = File(extracted, renamed.name)
                verify("extract", child)
                check(child.readText() == "synthetic")
                val copy = client.copy(renamed, suite, "copy.txt")
                verify("copy", copy)
                val moved = client.move(copy, suite, "moved.txt")
                verify("move", moved, copy)
                val receipt = client.trash(moved)
                claim(File(suite, ".wangfind-trash"))
                delay(550)
                check(!moved.exists() && dispatch.tryReceive().isFailure)
                val restored = client.restore(receipt.id, "restored.txt")
                verify("restore", restored, moved)
                check(restored.readText() == "synthetic")
                check(verified == 8 && dispatch.tryReceive().isFailure)
                report("verified=$verified uris=$uriCount staleOldRows=$oldRows")
            } finally {
                scopeJob.cancelAndJoin()
                clean()
            }
        }

        private fun claim(file: File): File {
            val attrs = file.toPath().stat()
            check(attrs.fileKey() != null && (attrs.isDirectory || attrs.isRegularFile))
            check(owned.put(file, attrs) == null)
            return file
        }

        private suspend fun verify(stage: String, file: File, old: File? = null) {
            report("stage=$stage")
            claim(file)
            val parent = requireNotNull(file.parentFile)
            withTimeout(15_000) {
                check(dispatch.receive() == listOf(file.path)) { "Unexpected publication set" }
                val callback = callbacks.receive()
                check(callback.first == file.path) { "Unexpected scanner callback" }
                if (callback.second) uriCount++
                check(observed.receive() == setOf(parent))
                while (true) {
                    val rows = catalog.snapshot(volume, parent)
                    val evidence = rows.lifecycle[file.name]
                    if (evidence?.writing == false && evidence.trashed == false) {
                        if (old != null) {
                            check(Files.notExists(old.toPath(), NOFOLLOW_LINKS))
                            if (old.name in rows.hints) oldRows++
                        }
                        verified++
                        break
                    }
                    delay(150)
                }
            }
        }

        private fun clean() {
            var uncertain = 0
            // Delete only the exact objects claimed above. Never recursively clear a directory.
            for ((file, expected) in owned.entries.toList().asReversed()) {
                try {
                    val path = file.toPath()
                    if (Files.notExists(path, NOFOLLOW_LINKS)) continue
                    val current = path.stat()
                    if (file.canonicalFile != file || current.fileKey() != expected.fileKey() ||
                        (expected.isDirectory && !current.isDirectory) ||
                        (expected.isRegularFile && !expected.matches(current))) {
                        uncertain++
                        continue
                    }
                    Files.delete(path)
                } catch (_: Exception) {
                    uncertain++
                }
            }
            report("cleanupUncertain=$uncertain")
            check(uncertain == 0) { "Unconfirmed fixtures were retained for inspection" }
        }

        private fun report(message: String) {
            InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
                putString("stream", "WF_MEDIA_PUBLISH $message\n")
            })
        }
    }
}
