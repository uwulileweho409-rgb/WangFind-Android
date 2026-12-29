package com.wangfind.android.ui

import android.app.AppOpsManager
import android.os.Environment
import android.os.Looper
import android.os.Process
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangfind.android.MainActivity
import com.wangfind.android.MainModel
import com.wangfind.android.WangFind
import com.wangfind.android.storage.Volumes
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.ShadowEnvironment
import org.robolectric.shadows.ShadowStorageManager
import org.robolectric.shadows.StorageVolumeBuilder

@Implements(StorageManager::class)
class VolumeService : ShadowStorageManager() {
    companion object {
        @Volatile var unavailable = false
        @Volatile var failed = false
    }
    @Implementation
    override fun getStorageVolumes(): List<StorageVolume> {
        if (unavailable) {
            failed = true
            throw IllegalStateException("synthetic volume service restart")
        }
        return super.getStorageVolumes()
    }
}

@RunWith(AndroidJUnit4::class)
@Config(sdk = [31], application = WangFind::class, shadows = [RouteActivity::class, VolumeService::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class GrantReturnTest {
    private val files = TemporaryFolder()
    private val compose = createAndroidComposeRule<MainActivity>()
    @get:Rule val scenarioRule = RuleChain.outerRule(files).around(FreshActivityFactory()).around(compose)
    private lateinit var app: WangFind
    private lateinit var model: MainModel
    private lateinit var volume: File
    private lateinit var sample: File
    private var generation = -1L
    private val state get() = model.state.value

    @Before fun reset() {
        RouteActivity.attempts.clear()
        RouteActivity.blocked = emptySet()
        RouteActivity.missing = emptySet()
        VolumeService.unavailable = false
        VolumeService.failed = false
        compose.runOnIdle {
            app = compose.activity.application as WangFind
            model = ViewModelProvider(compose.activity)[MainModel::class.java]
            assertSame(app, model.getApplication<WangFind>())
            // Deliberately miss the AppOps callback, as on a device without an observer.
            app.storageGrants.close()
            generation = app.storageGrants.generation.value
        }
        volume = files.newFolder("synthetic").canonicalFile
        sample = File(volume, "望寻验收.txt").apply { writeText("original") }
        ShadowEnvironment.addExternalDir(volume.path)
        val storage = shadowOf(requireNotNull(app.getSystemService(StorageManager::class.java)))
        storage.resetStorageVolumeList()
        storage.addStorageVolume(StorageVolumeBuilder("primary", volume, "Synthetic", Process.myUserHandle(),
            Environment.MEDIA_MOUNTED).setIsPrimary(true).build())
        allow(false)
        compose.onNodeWithText("授权访问文件").assertIsDisplayed()
    }

    private fun allow(granted: Boolean) {
        shadowOf(requireNotNull(app.getSystemService(AppOpsManager::class.java))).setMode(
            "android:manage_external_storage", app.applicationInfo.uid, app.packageName,
            if (granted) AppOpsManager.MODE_ALLOWED else AppOpsManager.MODE_IGNORED,
        )
        assertEquals(granted, Volumes.granted(app))
        assertEquals(generation, app.storageGrants.generation.value)
    }

    @After fun cleanup() {
        VolumeService.unavailable = false
        if (::app.isInitialized) {
            runBlocking { withTimeout(15_000) { app.processScope.coroutineContext.job.cancelAndJoin() } }
            app.index.close()
        }
        if (::sample.isInitialized) assertEquals("original", sample.readText())
    }

    private fun returnFromSettings(granted: Boolean) {
        val scenario = compose.activityRule.scenario
        scenario.moveToState(Lifecycle.State.CREATED)
        allow(granted)
        scenario.moveToState(Lifecycle.State.RESUMED)
    }

    private fun launchPermission() {
        compose.onNodeWithText("授权访问文件").assertIsDisplayed().performTouchInput { click() }
        compose.waitForIdle()
        assertEquals(1, RouteActivity.attempts.size)
        assertFalse(state.granted)
        returnFromSettings(true)
    }

    private fun await(timeout: Long, ready: () -> Boolean) {
        compose.waitUntil(timeout) {
            // The Activity and model also use Android's paused main looper outside Compose.
            shadowOf(Looper.getMainLooper()).idleFor(110, TimeUnit.MILLISECONDS)
            ready()
        }
    }

    private fun browse() {
        await(20_000) { state.granted && state.path == volume.path && !state.loading }
        compose.onNodeWithText("文件").assertIsDisplayed().performTouchInput { click() }
        await(20_000) { !state.loading && state.items.any { it.path == sample.path } }
        compose.onNodeWithText(sample.name).assertIsDisplayed()
    }

    @Test fun noNotificationGrantRevokeAndRecover() {
        launchPermission()
        browse()
        compose.onNodeWithText(sample.name).performTouchInput { longClick() }
        compose.onNodeWithText("已选 1 项").assertIsDisplayed()
        returnFromSettings(false)
        compose.onNodeWithText("授权访问文件").assertIsDisplayed()
        compose.onNodeWithText(sample.name).assertDoesNotExist()
        assertFalse(state.granted)
        assertTrue(state.selected.isEmpty() && state.items.isEmpty() && state.roots.isEmpty())
        returnFromSettings(true)
        browse()
        assertTrue(state.selected.isEmpty())
    }

    @Test fun volumeFailureAfterGrantIsRecoverable() {
        VolumeService.unavailable = true
        launchPermission()
        await(15_000) { VolumeService.failed }
        assertTrue(Volumes.granted(app))
        await(5_000) { state.granted && !state.loading && state.error != null }
        compose.onNodeWithText("存储设备暂不可用，请重新连接并刷新。").assertIsDisplayed()
        assertTrue(state.items.isEmpty() && state.roots.isEmpty())
        VolumeService.unavailable = false
        compose.onNodeWithContentDescription("刷新").assertIsDisplayed().performTouchInput { click() }
        browse()
    }
}
