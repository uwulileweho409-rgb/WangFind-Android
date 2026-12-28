package com.wangfind.android.benchmark

import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.lifecycle.lifecycleScope
import androidx.test.filters.SdkSuppress
import com.wangfind.android.MainActivity
import com.wangfind.android.MainModel
import com.wangfind.android.model.Page
import com.wangfind.android.model.UiState
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Measure the actual MainActivity view, without a UIAutomator dump, test clock or forced redraw. */
@SdkSuppress(minSdkVersion = 31, maxSdkVersion = 31)
@OptIn(InternalComposeUiApi::class)
internal class ArrivalFrameProbe(
    private val activity: MainActivity,
    private val model: MainModel,
    private val file: File,
    private val bytes: Long
) : ViewTreeObserver.OnPreDrawListener {
    private val finished = CompletableDeferred<Long>()
    private val view get() = activity.window.decorView
    private var observing: Job? = null
    @Volatile private var started = 0L
    @Volatile private var ready = 0L
    @Volatile private var preDraw = 0L
    @Volatile private var frames = 0

    fun diagnostics() = "started=${started > 0} model=${ready > 0} frames=$frames text=${preDraw > 0}"

    fun attach() {
        check(view.isHardwareAccelerated && view.isAttachedToWindow && view.hasWindowFocus())
        check(view.composeRoot() != null && !containsReadyFile(model.state.value))
        observing = activity.lifecycleScope.launch {
            model.state.collect { state ->
                if (ready == 0L && state.items.any {
                    it.path == file.path || it.name.startsWith(".pending-") && it.name.endsWith("-" + file.name)
                }) guard {
                    val now = clockNs()
                    check(started != 0L && now >= started) { "File visible before publication" }
                    check(containsReadyFile(state))
                    ready = now
                }
            }
        }
        view.viewTreeObserver.addOnPreDrawListener(this)
    }

    fun begin() {
        check(started == 0L && !finished.isCompleted)
        started = clockNs()
    }

    override fun onPreDraw(): Boolean {
        if (ready == 0L || preDraw > 0L || finished.isCompleted) return true
        frames++
        guard {
            val root = checkNotNull(view.composeRoot())
            if (!containsReadyFile(model.state.value)) return@guard
            if (!visibleName(root.semanticsOwner.unmergedRootSemanticsNode)) return@guard
            preDraw = clockNs()
            view.viewTreeObserver.registerFrameCommitCallback {
                val committed = clockNs()
                if (!finished.isCompleted) guard {
                    check(view.hasWindowFocus() && containsReadyFile(model.state.value))
                    check(visibleName(root.semanticsOwner.unmergedRootSemanticsNode))
                    finished.complete(committed)
                }
            }
        }
        return true
    }

    fun detach() {
        observing?.cancel()
        if (view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnPreDrawListener(this)
        finished.cancel()
    }

    suspend fun await(): Frame {
        val commit = checkNotNull(withTimeoutOrNull(12_000L) { finished.await() }) {
            "No matching hardware commit, model=${ready > 0} text=${preDraw > 0}"
        }
        check(started > 0L && ready >= started && preDraw >= ready && commit >= preDraw)
        return Frame(started, ready, preDraw, commit)
    }

    private fun containsReadyFile(state: UiState): Boolean {
        val row = state.items.singleOrNull { it.path == file.path } ?: return false
        return state.page == Page.HOME && state.granted && !state.picking && state.error == null &&
            row.name == file.name && !row.dir && !row.pending && !row.hidden && !row.baseline &&
            row.size == bytes && row.seen > 0L
    }

    private fun View.composeRoot(): ViewRootForTest? {
        if (this is ViewRootForTest) return this
        if (this is ViewGroup) {
            for (i in 0 until childCount) getChildAt(i).composeRoot()?.let { return it }
        }
        return null
    }

    private fun visibleName(node: SemanticsNode): Boolean {
        val text = node.config.getOrNull(SemanticsProperties.Text)
        if (text?.any { it.text == file.name } == true && node.layoutInfo.isAttached && node.layoutInfo.isPlaced) {
            val bounds = node.boundsInWindow
            if (bounds.isEmpty || bounds.left < 0 || bounds.top < 0 ||
                bounds.right > view.width || bounds.bottom > view.height ||
                bounds.width < node.size.width - 1 || bounds.height < node.size.height - 1) return false
            // FileNameText advertises the original label even when it draws an ellipsis.
            // Require the complete measured paragraph from this short synthetic name.
            val read = node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action ?: return false
            val layouts = mutableListOf<TextLayoutResult>()
            return read(layouts) && layouts.singleOrNull()?.let {
                it.layoutInput.text.text == file.name && !it.hasVisualOverflow
            } == true
        }
        return node.children.any(::visibleName)
    }

    // Surface probe failures on the instrumentation thread, preserving cleanup.
    private inline fun guard(block: () -> Unit) {
        try {
            block()
        } catch (failure: Exception) {
            finished.completeExceptionally(failure)
        }
    }

    internal data class Frame(val start: Long, val ready: Long, val preDraw: Long, val commit: Long)
}

internal fun clockNs(): Long = SystemClock.elapsedRealtimeNanos()
