package com.wangfind.android.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.Settings
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangfind.android.MainActivity
import com.wangfind.android.MainModel
import com.wangfind.android.WangFind
import com.wangfind.android.storage.Volumes
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowActivity
import org.robolectric.shadows.ShadowToast

private const val APP = Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION
private const val LIST = Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION

@Implements(Activity::class)
class RouteActivity : ShadowActivity() {
    companion object {
        val attempts = mutableListOf<Intent>()
        var blocked = emptySet<String>()
        var missing = emptySet<String>()
    }

    @Implementation
    protected fun startActivity(intent: Intent) {
        attempts += intent
        if (intent.action in blocked) throw SecurityException("synthetic OEM setting policy")
        if (intent.action in missing) throw ActivityNotFoundException("synthetic absent app setting")
    }
}

// AndroidX caches the first Application in the process. Robolectric instead creates
// one per method. Clear just that host-only factory cache across Activity scenarios.
internal class FreshActivityFactory : ExternalResource() {
    private fun reset() {
        ViewModelProvider.AndroidViewModelFactory::class.java.getDeclaredField("_instance")
            .apply { isAccessible = true }.set(null, null)
    }

    override fun before() = reset()
    override fun after() = reset()
}

@RunWith(AndroidJUnit4::class)
@Config(sdk = [31], application = WangFind::class, shadows = [RouteActivity::class])
class GrantRouteTest {
    private val compose = createAndroidComposeRule<MainActivity>()
    @get:Rule val scenario = RuleChain.outerRule(FreshActivityFactory()).around(compose)
    private val app get() = compose.activity.application as WangFind

    @Before fun reset() {
        RouteActivity.attempts.clear()
        RouteActivity.blocked = emptySet()
        RouteActivity.missing = emptySet()
        assertFalse(Volumes.granted(app))
        compose.runOnIdle {
            assertSame(app, ViewModelProvider(compose.activity)[MainModel::class.java].getApplication<WangFind>())
        }
    }

    @After fun cleanup() {
        val wang = app
        runBlocking { withTimeout(15_000) { wang.processScope.coroutineContext.job.cancelAndJoin() } }
        wang.index.close()
    }

    private fun checkLaunch(vararg actions: String) {
        compose.onNodeWithText("授权访问文件").assertIsDisplayed().performTouchInput { click() }
        compose.waitForIdle()
        val launched = RouteActivity.attempts
        assertEquals(actions.toList(), launched.map { it.action })
        assertEquals("package:" + app.packageName, launched.first().dataString)
        if (launched.size > 1) assertNull(launched[1].data)
        assertFalse(Volumes.granted(app))
        compose.onNodeWithContentDescription("设置").assertDoesNotExist()
    }

    @Test fun normalAppSettings() {
        checkLaunch(APP)
    }

    @Test fun missingDedicatedSettings() {
        RouteActivity.missing = setOf(APP)
        checkLaunch(APP, LIST)
    }

    @Test fun deniedDedicatedSettings() {
        RouteActivity.blocked = setOf(APP)
        checkLaunch(APP, LIST)
    }

    @Test fun bothUnavailableKeepGateAndShowManualRoute() {
        RouteActivity.missing = setOf(APP)
        RouteActivity.blocked = setOf(LIST)
        checkLaunch(APP, LIST)
        assertTrue(ShadowToast.getTextOfLatestToast().toString().contains("所有文件访问权限"))
        compose.onNodeWithText("授权访问文件").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithText("暂不授权").assertIsDisplayed().assertIsEnabled()
    }
}
