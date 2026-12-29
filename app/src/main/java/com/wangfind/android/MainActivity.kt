package com.wangfind.android

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.ReportDrawnWhen
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.wangfind.android.jobs.Workspace
import com.wangfind.android.model.Action
import com.wangfind.android.model.ThemeMode
import com.wangfind.android.model.UiState
import com.wangfind.android.preview.PreviewTarget
import com.wangfind.android.storage.Volumes
import kotlinx.coroutines.launch

/** The permission screen, a loaded page (even if empty), or a recoverable error is usable. */
internal val UiState.startupReady: Boolean get() = !granted || !loading || error != null

/** External intents can request a selection, never a filesystem operation or an implicit upload. */
class MainActivity : ComponentActivity() {
    private val model: MainModel by viewModels()
    private val legacy = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        model.foreground(true)
        if (!Volumes.granted(this)) toast("未授权，可在系统设置中重新允许")
    }
    private val incoming = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        model.finishImport(it)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val pick = intent?.action == Intent.ACTION_GET_CONTENT
        if (pick) {
            // Cancel by default, even when the caller supplied an unusable MIME filter.
            setResult(RESULT_CANCELED)
            val request = AttachmentRequest.from(intent)
            if (request == null) {
                toast("接收应用指定的文件类型无效或不兼容")
                finish()
                return
            }
            model.configure(true, request.multiple, request.types)
        } else model.configure(false, false, emptyList())
        setContent {
            val state by model.state.collectAsStateWithLifecycle()
            val overlay by model.overlay.collectAsStateWithLifecycle()
            val light = when (state.theme) {
                ThemeMode.SYSTEM -> !isSystemInDarkTheme()
                ThemeMode.LIGHT -> true
                ThemeMode.DARK, ThemeMode.AMOLED -> false
            }
            SideEffect {
                val controller = WindowCompat.getInsetsController(window, window.decorView)
                controller.isAppearanceLightStatusBars = light
                controller.isAppearanceLightNavigationBars = light
            }
            BackHandler { model.act(Action.Back) }
            Workspace(state, overlay, model)
            ReportDrawnWhen { state.startupReady }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                model.events.collect { event ->
                    try {
                        deliver(event)
                    } catch (_: ActivityNotFoundException) {
                        toast("没有能处理该操作的应用")
                    } catch (_: SecurityException) {
                        toast("操作被系统拒绝，请检查权限")
                    } catch (_: RuntimeException) {
                        toast("无法完成操作，请重试或减少所选文件")
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        model.foreground(true)
    }

    override fun onStop() {
        if (!isChangingConfigurations) model.foreground(false)
        super.onStop()
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private fun requestAccess() {
        val packageUri = Uri.fromParts("package", packageName, null)
        when {
            Build.VERSION.SDK_INT >= 30 -> {
                // The dedicated page may be absent or denied by the settings app.
                // This only opens system UI. onResume still checks the actual grant.
                if (!openAccessSettings(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, packageUri)) &&
                    !openAccessSettings(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))) {
                    Toast.makeText(
                        this, "无法打开授权页。请在系统设置中搜索“所有文件访问权限”，然后选择望寻。",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
            Volumes.granted(this) -> startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri))
            else -> legacy.launch(Volumes.legacyPermissions)
        }
    }

    private fun openAccessSettings(intent: Intent): Boolean = try {
        startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }

    private fun deliver(event: Event) {
        if (!model.mayDeliver(event)) return
        when (event) {
            Event.Permission -> requestAccess()
            Event.Finish -> finish()
            is Event.Import -> try {
                incoming.launch(arrayOf("*/*"))
            } catch (error: RuntimeException) {
                model.finishImport(emptyList())
                throw error
            }
            is Event.Message -> toast(event.text)
            is Event.Path -> {
                getSystemService(ClipboardManager::class.java)
                    ?.setPrimaryClip(ClipData.newPlainText("文件路径", event.value))
                if (Build.VERSION.SDK_INT < 33) toast("路径已复制")
            }
            is Event.Preview -> {
                val request = PreviewTarget.intent(this, event)
                if (request != null) startActivity(request) else toast("无法确认文件身份，请重新选择")
            }
            is Event.Transfer -> deliverFiles(event)
        }
    }

    private fun deliverFiles(event: Event.Transfer) {
        if (isFinishing || isDestroyed || !Volumes.granted(this)) return
        val result = event.readIntent("$packageName.documents")
        when (event.kind) {
            Event.Kind.PICK -> {
                if (!model.state.value.picking || event.uris.size > 1 && !model.state.value.canPickMany) return
                setResult(RESULT_OK, result)
                finish()
            }
            Event.Kind.OPEN -> startActivity(Intent.createChooser(result, "选择应用打开"))
            Event.Kind.SHARE -> startActivity(Intent.createChooser(result, "分享文件"))
        }
    }
}
