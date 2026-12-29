package com.wangfind.android

import android.app.AppOpsManager
import android.os.CancellationSignal
import android.os.Environment
import android.os.Looper
import android.os.Process
import android.os.storage.StorageManager
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.model.Action
import com.wangfind.android.model.Page
import com.wangfind.android.model.Sort
import com.wangfind.android.storage.Volumes
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.ShadowEnvironment
import org.robolectric.shadows.StorageVolumeBuilder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = WangFind::class)
@LooperMode(LooperMode.Mode.PAUSED)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class MainModelAlternateTest {
    @get:Rule val files = TemporaryFolder()
    private val app get() = ApplicationProvider.getApplicationContext<WangFind>()
    private val main get() = shadowOf(Looper.getMainLooper())
    private lateinit var model: MainModel
    private val ui get() = model.state.value
    private val pane get() = model.overlay.value
    private lateinit var folder: File
    private lateinit var other: File
    private val release = CountDownLatch(1)
    @Volatile private var observeNative: ((String, CancellationSignal, Int) -> Unit)? = null

    @Before fun prepare() {
        val root = files.newFolder("synthetic").canonicalFile
        folder = File(root, "A").apply { assertTrue(mkdir()) }
        other = File(root, "B").apply { assertTrue(mkdir()) }
        repeat(80) { index ->
            val name = "row-" + index.toString().padStart(3, '0') + ".txt"
            File(folder, name).writeBytes(ByteArray(index + 1))
        }
        File(folder, ".private.txt").writeText("synthetic")
        File(other, "inside.txt").writeText("synthetic")
        ShadowEnvironment.addExternalDir(root.path)
        val storage = shadowOf(requireNotNull(app.getSystemService(StorageManager::class.java)))
        storage.resetStorageVolumeList()
        storage.addStorageVolume(
            StorageVolumeBuilder("primary", root, "Synthetic", Process.myUserHandle(),
                Environment.MEDIA_MOUNTED).setIsPrimary(true).build()
        )
        grant(AppOpsManager.MODE_ALLOWED)
        runBlocking { withTimeout(20_000) { app.sync.deferred() } }
        model = MainModel(app, DirectoryReadObserver { folder, offset ->
            observeNative?.let { watch ->
                suspendCancellableCoroutine<Unit> { continuation ->
                    val signal = CancellationSignal()
                    continuation.invokeOnCancellation { signal.cancel() }
                    try {
                        watch(folder.path, signal, offset)
                        if (continuation.isActive) continuation.resumeWith(Result.success(Unit))
                    } catch (t: Throwable) {
                        if (continuation.isActive) continuation.resumeWith(Result.failure(t))
                    }
                }
            }
        })
        model.configure(false, false, emptyList())
        await("volume") { ui.granted && ui.path == root.path && !ui.loading }
        model.act(Action.Go(Page.FILES))
        await("primary") { ui.page == Page.FILES && !ui.loading && ui.items.any { it.path == folder.path } }
        model.act(Action.Dual)
        model.navigateOther(folder.path)
        firstPage()
    }

    @After fun dispose() {
        observeNative = null
        release.countDown()
        if (::model.isInitialized) {
            val job = model.viewModelScope.coroutineContext.job
            model.viewModelScope.cancel()
            await("model stopped") { job.isCompleted }
        }
        runBlocking { withTimeout(15_000) { app.processScope.coroutineContext.job.cancelAndJoin() } }
        main.idle()
        app.index.close()
    }

    private fun grant(mode: Int) {
        shadowOf(requireNotNull(app.getSystemService(AppOpsManager::class.java))).setMode(
            "android:manage_external_storage", app.applicationInfo.uid, app.packageName, mode
        )
        assertEquals(mode == AppOpsManager.MODE_ALLOWED, Volumes.granted(app))
    }

    private fun await(message: String, ready: () -> Boolean) = runBlocking {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (true) {
            main.idleFor(110, TimeUnit.MILLISECONDS)
            if (ready()) break
            if (System.nanoTime() >= end) {
                fail("$message, dual=${pane.dual}, rows=${pane.neighbors.size}, loading=${pane.loading}, error=${pane.error != null}")
            }
            delay(10)
        }
    }

    private fun firstPage() {
        await("first alternate page") {
            pane.dual && !pane.loading && pane.error == null && pane.alternate == folder.path &&
                pane.nextPage && pane.neighbors.size == 72
        }
    }

    private fun assertReplacing() {
        assertTrue(pane.dual && pane.loading && pane.error == null && !pane.nextPage && pane.neighbors.isEmpty())
    }

    private fun holdAppend(): CancellationSignal {
        val started = CountDownLatch(1)
        lateinit var held: CancellationSignal
        observeNative = { parent, signal, offset ->
            // A normal append delivers a new coherent prefix, not a stale
            // SQLite OFFSET page. Pause that real native snapshot.
            if (parent == folder.path && offset == 0) {
                held = signal
                started.countDown()
                check(release.await(45, TimeUnit.SECONDS))
            }
        }
        model.loadOther(true)
        main.idle()
        assertTrue("alternate native page reached delivery barrier", started.await(15, TimeUnit.SECONDS))
        assertTrue(pane.loading && pane.neighbors.size == 72)
        observeNative = null
        return held
    }

    @Test fun sortingAndHiddenChangesRetireThePreviousAlternateRowsImmediately() {
        assertEquals("row-000.txt", pane.neighbors.first().name)
        model.act(Action.Order(Sort.SIZE))
        assertReplacing()
        firstPage()
        assertEquals("row-079.txt", pane.neighbors.first().name)
        model.act(Action.Order(Sort.NAME))
        assertReplacing()
        firstPage()
        model.act(Action.ToggleHidden)
        assertReplacing()
        firstPage()
        assertTrue(pane.neighbors.any { it.name == ".private.txt" })
        model.act(Action.ToggleHidden)
        assertReplacing()
        firstPage()
        assertTrue(pane.neighbors.none { it.name.startsWith('.') })
    }

    @Test fun switchingPathsCancelsTheAppendAndRetiresTheOldNextPageFlag() {
        val signal = holdAppend()
        model.navigateOther(other.path)
        assertTrue(signal.isCanceled)
        assertEquals(other.path, pane.alternate)
        assertReplacing()
        release.countDown()
        await("replacement path") { !pane.loading && pane.neighbors.singleOrNull()?.name == "inside.txt" }
        assertFalse(pane.nextPage)
        assertNull(pane.error)
        assertEquals(other.path, File(pane.neighbors.single().path).parent)
    }

    @Test fun sqliteRootCycleCannotBlockAnAuthorizedLiveDirectory() {
        val primary = ui.items
        val signal = holdAppend()
        runBlocking {
            // This changes only index access, not actual mounted volumes or grants.
            // Native directory browsing must no longer be cancelled by it.
            app.index.setRoots(emptySet())
            assertFalse(signal.isCanceled)
            app.index.setRoots(ui.roots.keys.toSet())
        }
        release.countDown()
        await("all rows after an independent index cycle") {
            !pane.loading && !pane.nextPage && pane.neighbors.size == 80
        }
        assertEquals(80, pane.neighbors.distinctBy { it.path }.size)
        assertEquals(primary, ui.items)
        assertNull(pane.error)
    }

    @Test fun anActuallyOfflineVolumeRetiresTheNativePage() {
        holdAppend()
        val storage = shadowOf(requireNotNull(app.getSystemService(StorageManager::class.java)))
        storage.resetStorageVolumeList()
        release.countDown()
        await("retired native page on volume loss") {
            !pane.dual || !pane.loading && pane.error != null
        }
        assertTrue(pane.neighbors.isEmpty() && !pane.nextPage)
    }

    @Test fun closingWhileAppendingCannotReopenOrPublishAnError() {
        val signal = holdAppend()
        model.closeDual()
        assertTrue(signal.isCanceled)
        release.countDown()
        main.idleFor(200, TimeUnit.MILLISECONDS)
        assertFalse(pane.dual || pane.loading || pane.nextPage)
        assertTrue(pane.neighbors.isEmpty())
        assertNull(pane.error)
        model.act(Action.Dual)
        firstPage()
    }

    @Test fun missingAppOpsCallbackDoesNotKeepEitherPaneAfterRevocation() {
        app.storageGrants.close()
        val generation = app.storageGrants.generation.value
        holdAppend()
        grant(AppOpsManager.MODE_IGNORED)
        release.countDown()
        await("both panes retired") { !ui.granted && !pane.dual }
        assertEquals(generation, app.storageGrants.generation.value)
        assertTrue(ui.items.isEmpty() && ui.roots.isEmpty() && pane.neighbors.isEmpty())
        assertFalse(pane.loading || pane.nextPage)
    }

    private fun retireFirstFile() {
        val first = pane.neighbors.first()
        assertEquals("row-000.txt", first.name)
        assertTrue(File(first.path).delete())
        val before = app.sync.revision.value
        runBlocking {
            withTimeout(20_000) {
                app.index.forget(first.path)
                app.sync.deferred()
            }
        }
        assertTrue(app.sync.revision.value > before)
        main.idleFor(180, TimeUnit.MILLISECONDS)
    }

    private fun assertRemainingFiles() {
        await("fresh complete window") { !pane.loading && !pane.nextPage }
        assertNull(pane.error)
        val expected = (1..79).map { "row-" + it.toString().padStart(3, '0') + ".txt" }
        assertEquals(expected, pane.neighbors.map { it.name })
    }

    @Test fun aDeferredPrimaryRefreshCannotLeaveTheAlternateOffsetStale() {
        val chosen = setOf(folder.path)
        model.act(Action.Select(chosen))
        assertEquals(chosen, ui.selected)
        retireFirstFile()
        assertEquals(chosen, ui.selected)
        model.loadOther(true)
        assertRemainingFiles()
        model.act(Action.Select(emptySet()))
        main.idleFor(180, TimeUnit.MILLISECONDS)
        assertRemainingFiles()
    }

    @Test fun anUnrelatedRevisionDoesNotRereadAnOutstandingNativePrefix() {
        val signal = holdAppend()
        val before = app.sync.revision.value
        runBlocking { withTimeout(20_000) { app.sync.deferred() } }
        assertTrue(app.sync.revision.value > before)
        main.idleFor(180, TimeUnit.MILLISECONDS)
        assertFalse(signal.isCanceled)
        release.countDown()
        await("unchanged native prefix") { !pane.loading && !pane.nextPage && pane.neighbors.size == 80 }
        assertEquals((0..79).map { "row-" + it.toString().padStart(3, '0') + ".txt" },
            pane.neighbors.map { it.name })
    }

    @Test fun aMissedNativeEventIsRecoveredByTheNextExplicitRead() {
        val signal = holdAppend()
        retireFirstFile()
        // There is deliberately no real FileObserver in this paused host
        // scenario. An unrelated index revision cannot retire the native page.
        assertFalse(signal.isCanceled)
        release.countDown()
        await("old snapshot completes before explicit local read") { !pane.loading }
        model.loadOther()
        assertRemainingFiles()
    }
}
