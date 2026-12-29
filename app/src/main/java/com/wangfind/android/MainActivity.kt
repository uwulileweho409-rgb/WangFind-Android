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
        val types = if (pick) runCatching {
            intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.take(32)?.filterNotNull()
                ?.filter { it.length in 3..255 && '/' in it }
                ?.takeIf { it.isNotEmpty() } ?: listOfNotNull(intent.type)
        }.getOrDefault(emptyList()) else emptyList()
        val multiple = pick && runCatching { intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false) }.getOrDefault(false)
        model.configure(pick, multiple, types)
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
        check(Volumes.granted(this))
        val first = event.uris.first()
        val single = event.uris.size == 1
        val result = Intent().apply {
            clipData = ClipData("望寻", arrayOf(event.mime), ClipData.Item(first)).also { clip ->
                event.uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
            }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        when (event.kind) {
            Event.Kind.PICK -> {
                if (!model.state.value.picking || !single && !model.state.value.canPickMany) return
                if (single) result.setDataAndType(first, event.mime) else result.type = event.mime
                setResult(RESULT_OK, result)
                finish()
            }
            Event.Kind.OPEN -> {
                result.action = Intent.ACTION_VIEW
                result.setDataAndType(first, event.mime)
                startActivity(Intent.createChooser(result, "选择应用打开"))
            }
            Event.Kind.SHARE -> {
                result.type = event.mime
                if (single) {
                    result.action = Intent.ACTION_SEND
                    result.putExtra(Intent.EXTRA_STREAM, first)
                } else {
                    result.action = Intent.ACTION_SEND_MULTIPLE
                    result.putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(event.uris))
                }
                startActivity(Intent.createChooser(result, "分享文件"))
            }
        }
    }
}
