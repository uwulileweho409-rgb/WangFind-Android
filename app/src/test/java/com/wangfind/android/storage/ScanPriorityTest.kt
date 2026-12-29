package com.wangfind.android.storage

import android.app.AppOpsManager
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.os.Environment
import android.os.FileObserver
import android.os.Process
import android.os.storage.StorageManager
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.index.FileIndex
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.ShadowEnvironment
import org.robolectric.shadows.StorageVolumeBuilder

/** Exercise real gate acquisition and listings without relying on scheduler delays. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ScanPriorityTest {
    @get:Rule val files = TemporaryFolder()
    private lateinit var volume: File
    private lateinit var index: FileIndex
    private lateinit var sync: SyncEngine
    private val process = SupervisorJob()
    private val owner = ThreadLocal<String>()
    private val order = CopyOnWriteArrayList<String>()
    private val entered = CountDownLatch(1)
    private val release = CountDownLatch(1)
    @Volatile private var pause: String? = null

    @Before fun prepare() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        volume = files.newFolder("synthetic").canonicalFile
        ShadowEnvironment.addExternalDir(volume.path)
        val manager = shadowOf(requireNotNull(app.getSystemService(StorageManager::class.java)))
        manager.resetStorageVolumeList()
        manager.addStorageVolume(StorageVolumeBuilder("primary", volume, "Synthetic", Process.myUserHandle(),
            Environment.MEDIA_MOUNTED).setIsPrimary(true).build())
        shadowOf(requireNotNull(app.getSystemService(AppOpsManager::class.java))).setMode(
            "android:manage_external_storage", app.applicationInfo.uid, app.packageName, AppOpsManager.MODE_ALLOWED
        )
        assertEquals(volume, Volumes.list(app).single().dir)
        // Volumes.list runs inside the real scanner mutex, before opening an index batch.
        val context = object : ContextWrapper(app) {
            override fun getSystemService(name: String): Any? {
                val caller = owner.get()
                if (name == Context.STORAGE_SERVICE && caller != null) {
                    order.add(caller)
                    if (caller == pause) {
                        entered.countDown()
                        check(release.await(15, TimeUnit.SECONDS)) { "Synthetic volume lookup was not released" }
                    }
                }
                return super.getSystemService(name)
            }
        }
        index = FileIndex(app, "scan-priority.db")
        val scope = CoroutineScope(process + Dispatchers.IO + owner.asContextElement("observer"))
        sync = SyncEngine(context, scope, index, UserOptions(app))
        runBlocking { withTimeout(20_000) { sync.deferred() } }
        assertEquals(volume, sync.roots.value!!.single().dir)
        order.clear()
    }

    @After fun close() {
        release.countDown()
        runBlocking { withTimeout(15_000) { process.cancelAndJoin() } }
        if (::index.isInitialized) index.close()
    }

    // UNDISPATCHED on the IO dispatcher enters edit/deferred up to their first suspension.
    // The latch or enclosing edit already owns the gate at that point.
    @Test fun anEditDuringVolumeLookupPreemptsTheScanAndReplaysOnlyTheShallowObservation() =
        runBlocking<Unit>(Dispatchers.IO) {
            val child = File(volume, "new").apply { check(mkdir()) }
            val nested = File(child, "nested.txt").apply { writeText("synthetic") }
            pause = "observer"
            sync.refreshDirectories(setOf(volume))
            try {
                assertTrue(entered.await(15, TimeUnit.SECONDS))
                val edit = async(start = CoroutineStart.UNDISPATCHED) {
                    sync.edit(linkedSetOf()) { index.get(child.path) }
                }
                assertFalse(edit.isCompleted)
                release.countDown()
                assertNull("the old scan must not publish before the edit", withTimeout(15_000) { edit.await() })
                val replay = withTimeout(15_000) { sync.lastLocalScan.first { it != null }!! }
                assertEquals(1, replay.directories)
                assertNotNull(index.get(child.path))
                assertNull("a local observation must not become recursive", index.get(nested.path))
            } finally {
                release.countDown()
            }
        }

    @Test fun oneFileEditDoesNotDescendIntoUnrelatedNewFolders() = runBlocking<Unit>(Dispatchers.IO) {
        val sibling = File(volume, "unrelated").apply { check(mkdir()) }
        val nested = File(sibling, "deep.txt").apply { writeText("not part of the edit") }
        val target = File(volume, "created.txt")
        sync.edit(linkedSetOf(volume)) { target.writeText("synthetic") }
        withTimeout(15_000) { sync.revision.first { index.get(target.path) != null } }
        val report = sync.lastLocalScan.value
        assertNull("ordinary file edits must not walk the entire volume", index.get(nested.path))
        assertNotNull("the parent must have been read through the single-level path", report)
        assertEquals(1, report!!.directories)
        assertNotNull(index.get(sibling.path))
    }

    @Test fun aTreeEditWalksOnlyThePublishedSubtreeAndItsShallowParents() = runBlocking<Unit>(Dispatchers.IO) {
        val sibling = File(volume, "unrelated").apply { check(mkdir()) }
        val sentinel = File(sibling, "deep.txt").apply { writeText("not part of this operation") }
        val old = File(volume, "old")
        val published = File(volume, "new")
        val leaf = File(published, "sub/leaf.txt")
        sync.edit(linkedSetOf(volume), linkedSetOf(old, published)) {
            check(leaf.parentFile!!.mkdirs())
            leaf.writeText("published")
        }
        withTimeout(15_000) { sync.revision.first { index.get(leaf.path) != null } }
        assertNull("a new sibling of the moved folder is outside the edit", index.get(sentinel.path))
        val report = withTimeout(15_000) { sync.lastLocalScan.first { it != null }!! }
        assertEquals("parent, new and new/sub only", 3, report.directories)
        assertNotNull(index.get(sibling.path))
        assertNotNull(index.get(leaf.path))
    }

    @Test fun aWorkerAlreadyQueuedOnTheMutexCannotOvertakeAnEdit() = runBlocking<Unit>(Dispatchers.IO) {
        pause = "active"
        val active = async(owner.asContextElement("active")) { sync.deferred() }
        try {
            assertTrue(entered.await(15, TimeUnit.SECONDS))
            val waiting = async(owner.asContextElement("queued"), start = CoroutineStart.UNDISPATCHED) {
                sync.deferred()
            }
            val edit = async(start = CoroutineStart.UNDISPATCHED) {
                sync.edit(linkedSetOf()) { order.add("edit") }
            }
            assertFalse(waiting.isCompleted)
            assertFalse(edit.isCompleted)
            release.countDown()
            withTimeout(15_000) { edit.await(); waiting.await(); active.join() }
            assertTrue("the active scan should have yielded", active.isCancelled)
            assertTrue(order.toString(), order.indexOf("edit") in 0 until order.indexOf("queued"))
        } finally {
            release.countDown()
        }
    }

    @Test fun cancellingAnEditWaitingOnTheMutexStillReplaysTheInterruptedObservation() =
        runBlocking<Unit>(Dispatchers.IO) {
            val directory = File(volume, "waiting").apply { check(mkdir()) }
            pause = "observer"
            sync.refreshDirectories(setOf(volume))
            try {
                assertTrue(entered.await(15, TimeUnit.SECONDS))
                val edit = async(start = CoroutineStart.UNDISPATCHED) {
                    sync.edit(linkedSetOf()) { fail("a cancelled mutation must never run") }
                }
                assertFalse(edit.isCompleted)
                withTimeout(15_000) { edit.cancelAndJoin() }
                assertTrue(edit.isCancelled)
                release.countDown()
                val replay = withTimeout(15_000) { sync.lastLocalScan.first { it != null }!! }
                assertEquals("one interrupted attempt and its replacement", 2, order.count { it == "observer" })
                assertEquals(1L, replay.sequence)
                assertEquals(1, replay.directories)
                assertNotNull(index.get(directory.path))
            } finally {
                release.countDown()
            }
        }

    @Test fun aBackgroundWorkerThatWaitedAcrossForegroundDoesNotStartAnotherAudit() =
        runBlocking<Unit>(Dispatchers.IO) {
            val unlock = CompletableDeferred<Unit>()
            val edit = async(start = CoroutineStart.UNDISPATCHED) { sync.edit(linkedSetOf()) { unlock.await() } }
            try {
                val worker = async(owner.asContextElement("late"), start = CoroutineStart.UNDISPATCHED) {
                    sync.deferred()
                }
                assertFalse(worker.isCompleted)
                sync.foreground(true)
                unlock.complete(Unit)
                withTimeout(15_000) { edit.await(); worker.await() }
                assertFalse("the worker reached volume enumeration after resume: $order", "late" in order)
            } finally {
                unlock.complete(Unit)
            }
        }

    @Test fun userCancellationVetoesAWorkerAlreadyWaitingForAnEdit() = runBlocking<Unit>(Dispatchers.IO) {
        val unlock = CompletableDeferred<Unit>()
        val edit = async(start = CoroutineStart.UNDISPATCHED) { sync.edit(linkedSetOf()) { unlock.await() } }
        try {
            val worker = async(owner.asContextElement("cancelled"), start = CoroutineStart.UNDISPATCHED) {
                sync.deferred()
            }
            assertFalse(worker.isCompleted)
            sync.cancel()
            unlock.complete(Unit)
            withTimeout(15_000) { edit.await(); worker.join() }
            assertFalse("a cancelled worker reached volume enumeration: $order", "cancelled" in order)
        } finally {
            unlock.complete(Unit)
        }
    }

    @Test fun userCancellationRetiresInterruptedWorkButKeepsTheNextObservation() =
        runBlocking<Unit>(Dispatchers.IO) {
            val old = File(volume, "old").apply { check(mkdir()) }
            val next = File(volume, "next").apply { check(mkdir()) }
            val retired = File(old, "retired").apply { check(mkdir()) }
            val fresh = File(next, "fresh").apply { check(mkdir()) }
            pause = "observer"
            sync.refreshDirectories(setOf(old))
            try {
                assertTrue(entered.await(15, TimeUnit.SECONDS))
                val edit = async(start = CoroutineStart.UNDISPATCHED) {
                    sync.edit(linkedSetOf()) { sync.cancel() }
                }
                assertFalse(edit.isCompleted)
                release.countDown()
                withTimeout(15_000) { edit.await() }
                sync.refreshDirectories(setOf(next))
                withTimeout(15_000) { sync.revision.first { index.get(fresh.path) != null } }
                assertNull("explicit cancellation must retire the old replay", index.get(retired.path))
                assertNotNull(index.get(fresh.path))
            } finally {
                release.countDown()
            }
        }

    @Test fun aCloseCrossingAnEditCannotPublishAReplacementAtTheSamePath() = runBlocking<Unit>(Dispatchers.IO) {
        val file = File(volume, "transfer.mp4").apply { writeText("old") }
        val close = checkNotNull(watchEvent(volume, FileObserver.CLOSE_WRITE, file.name, emptySet()))
        assertEquals(setOf(file.path), close.closed)
        // Inject only the platform event. No kernel watcher or foreground reconciliation
        // should contribute a second observation or a completion hint for the new file.
        val schedule = SyncEngine::class.java.getDeclaredMethod("schedule", Request::class.java)
        schedule.isAccessible = true
        sync.edit(linkedSetOf()) {
            schedule.invoke(sync, close)
            check(file.delete())
            file.writeText("replacement")
        }
        withTimeout(15_000) { sync.revision.first { index.get(file.path) != null } }
        val current = requireNotNull(index.get(file.path))
        assertEquals(file.length(), current.size)
        assertTrue("only the prior occupant was closed", current.pending)
    }
}
