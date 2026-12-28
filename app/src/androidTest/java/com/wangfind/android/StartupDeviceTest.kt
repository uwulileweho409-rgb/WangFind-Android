package com.wangfind.android

import android.content.ComponentName
import android.content.pm.PackageManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.Configuration
import androidx.work.WorkManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Use the installed merged manifest. No grant, files, or work submissions are required. */
@RunWith(AndroidJUnit4::class)
class StartupDeviceTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext

    @Suppress("DEPRECATION")
    @Test fun appStartupRetainsLifecycleAndProfileButDoesNotInitializeWorkManager() {
        val provider = ComponentName(app.packageName, "androidx.startup.InitializationProvider")
        val info = app.packageManager.getProviderInfo(provider, PackageManager.GET_META_DATA)
        val metadata = requireNotNull(info.metaData)
        assertFalse(info.exported)
        assertFalse(metadata.containsKey("androidx.work.WorkManagerInitializer"))
        assertEquals("androidx.startup", metadata.getString("androidx.lifecycle.ProcessLifecycleInitializer"))
        assertEquals("androidx.startup", metadata.getString("androidx.profileinstaller.ProfileInstallerInitializer"))
    }

    @Test fun applicationContextCanInitializeBackgroundSchedulingWithoutAnActivity() {
        assertTrue(app is Configuration.Provider)
        val provider = app as Configuration.Provider
        assertSame(provider.workManagerConfiguration, provider.workManagerConfiguration)
        assertSame(WorkManager.getInstance(app), WorkManager.getInstance(app))
    }
}
