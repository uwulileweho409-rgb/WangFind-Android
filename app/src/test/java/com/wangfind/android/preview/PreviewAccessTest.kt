package com.wangfind.android.preview

import android.app.AppOpsManager
import android.content.Intent
import android.content.res.Configuration
import android.os.Environment
import android.os.Looper
import android.os.Process
import android.os.storage.StorageManager
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ApplicationProvider
import com.wangfind.android.WangFind
import com.wangfind.android.archive.ArchiveActivity
import com.wangfind.android.storage.Volumes
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowEnvironment
import org.robolectric.shadows.StorageVolumeBuilder

/** Lifecycle and access transitions only. No screenshot or real device is required. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], qualifiers = "port", application = WangFind::class)
@LooperMode(LooperMode.Mode.PAUSED)
class PreviewAccessTest {
    @get:Rule val temp = TemporaryFolder()
    private val app get() = ApplicationProvider.getApplicationContext<WangFind>()
    private val main get() = shadowOf(Looper.getMainLooper())
    private lateinit var root: File

    private fun grant(mode: Int) = shadowOf(requireNotNull(app.getSystemService(AppOpsManager::class.java)))
        .setMode("android:manage_external_storage", app.applicationInfo.uid, app.packageName, mode)

    @Before fun prepare() {
        root = temp.newFolder("synthetic").canonicalFile
        ShadowEnvironment.addExternalDir(root.path)
        val storage = shadowOf(requireNotNull(app.getSystemService(StorageManager::class.java)))
        storage.resetStorageVolumeList()
        storage.addStorageVolume(StorageVolumeBuilder("primary", root, "Synthetic", Process.myUserHandle(),
            Environment.MEDIA_MOUNTED).setIsPrimary(true).build())
        grant(AppOpsManager.MODE_ALLOWED)
        assertEquals(root, Volumes.list(app).single().dir)
    }

    @After fun stop() {
        runBlocking { withTimeout(15_000) { app.processScope.coroutineContext.job.cancelAndJoin() } }
        main.idle()
        app.index.close()
    }

    @Test fun activePreviewRetiresOnGrantChange() = exercise(PreviewActivity::class.java, false)
    @Test fun activeArchiveRetiresOnGrantChange() = exercise(ArchiveActivity::class.java, false)
    @Test fun previewRechecksAccessOnResumeWithoutCallbacks() = exercise(PreviewActivity::class.java, true)
    @Test fun archiveRechecksAccessOnResumeWithoutCallbacks() = exercise(ArchiveActivity::class.java, true)

    @Test fun previewSurvivesPauseStopAndRotation() = retained(PreviewActivity::class.java)
    @Test fun archiveSurvivesPauseStopAndRotation() = retained(ArchiveActivity::class.java)

    private fun fixture(type: Class<*>): File =
        if (type == ArchiveActivity::class.java) {
            File(root, "sample.zip").apply {
                ZipOutputStream(outputStream()).use { zip ->
                    zip.putNextEntry(ZipEntry("sample.txt"))
                    zip.write("sample".toByteArray())
                    zip.closeEntry()
                }
            }
        } else File(root, "sample.txt").apply { writeText("sample") }

    private fun assertHidden(activity: ComponentActivity) {
        assertEquals(View.INVISIBLE, activity.findViewById<View>(android.R.id.content).visibility)
        assertTrue(activity.window.attributes.flags and FLAG_SECURE != 0)
    }

    private fun assertResumed(activity: ComponentActivity, secure: Boolean = false) {
        main.idle()
        assertFalse(activity.isFinishing)
        assertEquals(Lifecycle.State.RESUMED, activity.lifecycle.currentState)
        val content = activity.findViewById<ViewGroup>(android.R.id.content)
        assertEquals(View.VISIBLE, content.visibility)
        assertTrue(content.childCount > 0 && content.getChildAt(0).isShown)
        assertEquals(secure, activity.window.attributes.flags and FLAG_SECURE != 0)
    }

    private fun <T : ComponentActivity> retained(type: Class<T>) {
        val file = fixture(type)
        val bytes = file.readBytes()
        val controller = Robolectric.buildActivity(type, Intent(app, type).putExtra("path", file.path)).create()
        assertHidden(controller.get())
        controller.start().resume().visible()
        try {
            val original = controller.get()
            assertResumed(original)
            controller.pause()
            assertHidden(original)
            controller.resume()
            assertResumed(original)
            controller.pause().stop()
            assertHidden(original)
            controller.restart().start().resume()
            assertResumed(original)
            controller.configurationChange(Configuration(original.resources.configuration).apply {
                orientation = Configuration.ORIENTATION_LANDSCAPE
                screenWidthDp = 800
                screenHeightDp = 360
            }).visible() // The replacement window must also be attached by Robolectric.
            val rotated = controller.get()
            assertNotSame(original, rotated)
            assertEquals(Configuration.ORIENTATION_LANDSCAPE, rotated.resources.configuration.orientation)
            assertResumed(rotated)
            // A policy owned by another component must survive our pause and resume.
            rotated.window.addFlags(FLAG_SECURE)
            controller.pause()
            assertHidden(rotated)
            controller.resume()
            assertResumed(rotated, secure = true)
            assertArrayEquals(bytes, file.readBytes())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun <T : ComponentActivity> exercise(type: Class<T>, resume: Boolean) {
        val file = fixture(type)
        val bytes = file.readBytes()
        val monitor = app.storageGrants
        val intent = Intent(app, type).putExtra("path", file.path)
        val controller = Robolectric.buildActivity(type, intent).create().start().resume()
        try {
            monitor.changed("unrelated.app")
            main.idle()
            assertFalse(controller.get().isFinishing)
            if (resume) {
                controller.pause().stop()
                monitor.close() // An OEM build with no reliable AppOps callbacks.
                grant(AppOpsManager.MODE_IGNORED)
                assertFalse(Volumes.granted(app))
                controller.restart().start().resume()
            } else {
                // Regrant can precede notification delivery. Retire the original read anyway.
                monitor.changed(app.packageName)
                assertTrue(Volumes.granted(app))
            }
            main.idle()
            assertTrue("the stale reading surface remained open", controller.get().isFinishing)
            assertHidden(controller.get())
            assertArrayEquals(bytes, file.readBytes())
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
