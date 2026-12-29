package com.wangfind.android.archive

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import com.wangfind.android.WangFind
import com.wangfind.android.model.ThemeMode
import com.wangfind.android.ops.ArchiveRuleException
import com.wangfind.android.ops.FileOps
import com.wangfind.android.preview.PreviewTarget
import com.wangfind.android.preview.watchPreviewAccess
import com.wangfind.android.storage.Boundaries
import com.wangfind.android.storage.StaleEntry
import com.wangfind.android.storage.UserOptions
import com.wangfind.android.ui.SpacingTokens
import com.wangfind.android.ui.WangFindTheme
import java.io.File
import java.util.zip.ZipException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Internal, read-only browsing. No entry is extracted, launched or passed to another app. */
class ArchiveActivity : ComponentActivity() {
    private var pageActive by mutableStateOf(false)
    private var revision by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val options = UserOptions(this)
        val mode = options.theme
        val density = options.density
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val dark = when (mode) {
            ThemeMode.SYSTEM -> night
            ThemeMode.LIGHT -> false
            else -> true
        }
        val bars = if (dark) SystemBarStyle.dark(Color.TRANSPARENT)
            else SystemBarStyle.light(Color.TRANSPARENT, Color.BLACK)
        enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
        val target = PreviewTarget.from(intent)
        val initial = intent.getStringExtra("query").orEmpty().take(256)
        setContent {
            WangFindTheme(mode, density) {
                Surface(Modifier.fillMaxSize()) {
                    ArchiveRoute(target, initial, pageActive, revision, retry = { revision++ }, exit = { finish() })
                }
            }
        }
        watchPreviewAccess(target) { allowed ->
            if (allowed) revision++
            pageActive = allowed
        }
    }
}

internal sealed interface ArchiveLoad {
    data object Reading : ArchiveLoad
    data class Ready(val catalog: ArchiveCatalog, val bytes: Long) : ArchiveLoad
    data class Failure(val message: String) : ArchiveLoad
}

private val readLock = Mutex()

private suspend fun loadArchive(context: Context, target: PreviewTarget?): ArchiveLoad = withContext(Dispatchers.IO) {
    val scope = currentCoroutineContext()
    try {
        readLock.withLock {
            if (target == null) throw StaleEntry()
            val app = context.applicationContext as WangFind
            val volumes = target.volumes(app)
            val ops = FileOps(volumes.map { it.dir }, File(context.filesDir, "operations"),
                cancelled = { !scope.isActive })
            val file = ops.checked(Boundaries.checked(File(target.path), volumes, allowRoot = false))
            app.readiness.requireReady(file, volumes)
            target.check(app, file)
            val entries = ops.listArchive(file, limit = 50_000)
            val catalog = ArchiveCatalog.build(entries) { scope.ensureActive() }
            scope.ensureActive()
            target.check(app, Boundaries.checked(ops.checked(file), target.volumes(app), allowRoot = false))
            ArchiveLoad.Ready(catalog, target.facts.bytes)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: SecurityException) {
        ArchiveLoad.Failure("存储权限已变化，请返回望寻重新授权。")
    } catch (_: StaleEntry) {
        ArchiveLoad.Failure("文件已变化或暂不可用，请返回后重新选择。")
    } catch (rule: ArchiveRuleException) {
        ArchiveLoad.Failure(rule.message ?: "压缩包超出安全读取限制。")
    } catch (_: ZipException) {
        ArchiveLoad.Failure("压缩包损坏、已加密或使用了不支持的格式。")
    } catch (_: OutOfMemoryError) {
        ArchiveLoad.Failure("压缩包目录过大，可用内存不足。")
    } catch (_: Exception) {
        scope.ensureActive()
        ArchiveLoad.Failure("无法读取压缩包。文件可能已移动或被其他应用修改。")
    }
}

@Composable
private fun ArchiveRoute(
    target: PreviewTarget?, initial: String, pageActive: Boolean, revision: Int, retry: () -> Unit, exit: () -> Unit
) {
    val context = LocalContext.current.applicationContext
    val position = rememberArchivePosition(initial)
    val result = if (pageActive) {
        key(revision) {
            var data by remember(target, revision) { mutableStateOf<ArchiveLoad>(ArchiveLoad.Reading) }
            LaunchedEffect(target, revision) { data = loadArchive(context, target) }
            data
        }
    } else ArchiveLoad.Reading
    when (result) {
        is ArchiveLoad.Ready -> ArchiveBrowser(result, File(requireNotNull(target).path).name, position, retry, exit)
        else -> Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
            IconButton(onClick = exit) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回") }
            Column(
                Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(SpacingTokens.page),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(SpacingTokens.lg, Alignment.CenterVertically)
            ) {
                if (result is ArchiveLoad.Failure) {
                    Text("无法浏览", style = MaterialTheme.typography.titleMedium)
                    Text(result.message, textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Button(onClick = retry) { Text("重新读取") }
                } else {
                    CircularProgressIndicator()
                    Text("正在读取包内目录", style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}
