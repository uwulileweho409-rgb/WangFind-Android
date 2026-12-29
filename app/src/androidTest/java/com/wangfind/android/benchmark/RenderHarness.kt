package com.wangfind.android.benchmark

import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Build
import android.os.SystemClock
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.wangfind.android.index.FileIndex
import com.wangfind.android.model.Action
import com.wangfind.android.model.Page
import com.wangfind.android.model.SearchCadence
import com.wangfind.android.model.Sort
import com.wangfind.android.model.UiState
import com.wangfind.android.retainedSelection
import com.wangfind.android.storage.Browser
import com.wangfind.android.storage.DirectoryBook
import com.wangfind.android.storage.UserOptions
import com.wangfind.android.storage.Volume
import com.wangfind.android.ui.WangFindApp
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun tick() = SystemClock.elapsedRealtimeNanos()

internal class RenderSample(
    val case: String, val query: String = "", val folder: File? = null, val live: Boolean = false
) {
    private val complete = CountDownLatch(1)
    private val bound = AtomicBoolean(false)
    private val firstDraw = AtomicLong()
    private val commit = AtomicLong()
    @Volatile private var needCommit = false
    @Volatile private var failure: Exception? = null

    @Volatile var started = 0L
    @Volatile var dispatched = 0L
    @Volatile var reading = 0L
    @Volatile var fetched = 0L
    @Volatile var explained = 0L
    @Volatile var prepared = 0L
    @Volatile var ready = 0L
    @Volatile var firstStem = ""
    @Volatile var rows = 0

    fun onComposition(view: View) {
        if (!bound.compareAndSet(false, true)) return
        // Register during composition of the populated page, before ViewRoot draws it.
        if (Build.VERSION.SDK_INT >= 29 && view.isHardwareAccelerated) {
            needCommit = true
            view.viewTreeObserver.registerFrameCommitCallback {
                commit.compareAndSet(0L, tick())
                complete.countDown()
            }
        }
        view.invalidate()
    }

    fun onDraw() {
        if (firstDraw.compareAndSet(0L, tick()) && !needCommit) complete.countDown()
    }

    fun abort(error: Exception) {
        failure = error
        complete.countDown()
    }

    fun awaitMetrics(): Map<String, Long> {
        check(complete.await(30, TimeUnit.SECONDS)) {
            "No completed frame for $case, dispatched=${dispatched != 0L}, ready=${ready != 0L}"
        }
        failure?.let { throw it }
        val draw = firstDraw.get()
        check(started > 0 && dispatched >= started && reading >= dispatched && ready >= reading && draw >= ready)
        check(fetched >= reading && explained >= fetched && prepared >= explained && ready >= prepared)
        check(firstStem.isNotBlank() && rows in 1..72)
        val metrics = linkedMapOf(
            "dispatch" to dispatched - started,
            "queue" to reading - dispatched,
            "load" to ready - reading,
            "read" to fetched - reading,
            "project" to explained - fetched,
            "prepare" to prepared - explained,
            "return_main" to ready - prepared,
            "layout_draw" to draw - ready,
            "ready" to ready - started,
            "draw" to draw - started
        )
        if (needCommit) {
            check(commit.get() >= draw) { "Commit did not follow a populated draw" }
            metrics["commit"] = commit.get() - started
            metrics["present"] = commit.get() - draw
        }
        return metrics
    }
}

/**
 * A dedicated debug test Activity avoids MainActivity's real storage permission and
 * app-wide scanner. Keep delay, page size, hints and sorting aligned with MainModel.
 * The production WangFindApp receives actual state and text-change callbacks.
 */
internal class RenderHarness(
    private val activity: ComponentActivity,
    private val index: FileIndex,
    private val volume: Volume,
    book: DirectoryBook
) {
    private data class Frame(val ui: UiState, val complete: RenderSample? = null)
    private val state = MutableStateFlow(
        Frame(UiState(
            page = Page.SEARCH, granted = true, path = volume.root,
            tabs = listOf(volume.root), roots = mapOf(volume.root to volume.label),
            recordSearch = false, sort = Sort.NEWEST
        ))
    )
    private val pending = AtomicReference<RenderSample?>(null)
    // Exercise both current and interrupted-rule checks without opening real user options.
    // The disposable root name identifies a read-only, empty preference namespace.
    private val settings = UserOptions(object : ContextWrapper(activity.applicationContext) {
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            baseContext.getSharedPreferences("wf-render-rules-" + volume.dir.name, mode)
    })
    private val browser = Browser(index, book, settings)
    private val searchCadence = SearchCadence()

    @Composable
    fun Content() {
        val frame by state.collectAsStateWithLifecycle()
        val view = LocalView.current
        val sample = frame.complete
        SideEffect { sample?.onComposition(view) }
        Box(Modifier.fillMaxSize().drawWithContent {
            drawContent()
            sample?.onDraw()
        }) {
            WangFindApp(frame.ui) { dispatch(it) }
        }
    }

    fun arm(sample: RenderSample) {
        check(pending.compareAndSet(null, sample))
    }

    fun folder(sample: RenderSample) {
        val path = checkNotNull(sample.folder).path
        arm(sample)
        sample.started = tick()
        dispatch(Action.Browse(path))
    }

    private fun dispatch(action: Action) {
        val sample = pending.get() ?: return
        val dir = sample.folder
        if (dir == null) {
            if (action !is Action.Search || action.query != sample.query) return
        } else if (action !is Action.Browse || action.path != dir.path) return
        if (!pending.compareAndSet(sample, null)) return
        sample.dispatched = tick()
        val sort = if (dir == null) Sort.NEWEST else Sort.NAME
        val path = dir?.path ?: volume.root
        val request = state.value.ui.copy(
            page = if (dir == null) Page.SEARCH else Page.FILES,
            query = sample.query, path = path, tabs = listOf(path), sort = sort,
            loading = true, items = emptyList(), hints = emptyMap(), more = false
        )
        state.value = Frame(request)
        val wait = if (dir == null) searchCadence.waitMillis(sample.query, SystemClock.uptimeMillis()) else 0L
        // MainModel queues every explicit first page on the next main loop turn.
        activity.lifecycleScope.launch(Dispatchers.Main) {
            try {
                val (page, hints, more) = withContext(Dispatchers.IO) {
                    if (wait > 0) delay(wait)
                    sample.reading = tick()
                    val list = if (dir == null) {
                        index.search(sample.query, sort, 73)
                    } else if (sample.live) {
                        // The Files surface reads a real one-level directory.
                        browser.displayPage(dir, listOf(volume), sort, false, 73, 0, forceLive = true)
                    } else {
                        // Keep the synthetic SQLite-only case as a historical control.
                        browser.page(dir, listOf(volume), sort, false, 73, 0)
                    }
                    sample.fetched = tick()
                    val rows = list.take(72).toMutableList()
                    val hints = if (dir == null) index.matchHints(sample.query, rows) else emptyMap()
                    sample.explained = tick()
                    if (dir == null) check(hints.containsKey(rows.first().path)) {
                        "Expected a match explanation for ${sample.case}"
                    }
                    Triple(rows, hints, list.size > 72).also { sample.prepared = tick() }
                }
                // Keep row de-duplication and final state assembly in the same phase
                // and dispatcher as MainModel, before publishing the ready timestamp.
                val items = page.distinctBy { it.path }
                val loaded = request.copy(
                    items = items, hints = hints, selected = request.retainedSelection(items),
                    loading = false, more = more
                )
                sample.firstStem = loaded.items.first().name.substringBeforeLast('.')
                sample.rows = loaded.items.size
                sample.ready = tick()
                state.value = Frame(loaded.copy(listingGeneration = sample.started), sample)
            } catch (failure: Exception) {
                sample.abort(failure)
            }
        }
    }
}
