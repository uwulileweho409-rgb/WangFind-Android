package com.wangfind.android.preview

import android.os.Build
import android.view.View
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.activity.ComponentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.wangfind.android.WangFind
import com.wangfind.android.storage.Volumes
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Bind a read-only surface to one grant. Install after setContent, before its first frame. */
internal fun ComponentActivity.watchPreviewAccess(target: PreviewTarget?, setActive: (Boolean) -> Unit) {
    val app = application as WangFind
    val changes = app.storageGrants.generation
    // A missing target can show an error, but cannot open any file.
    val bound = target?.generation ?: changes.value
    val content = requireNotNull(findViewById<View>(android.R.id.content))
    if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)
    var addedSecure = false

    fun hide() {
        if (window.attributes.flags and FLAG_SECURE == 0) {
            window.addFlags(FLAG_SECURE)
            addedSecure = true
        }
        // Redact synchronously, even when Compose is paused or has an old frame.
        content.visibility = View.INVISIBLE
    }

    fun retire() {
        hide()
        setActive(false)
        if (!isFinishing) finish()
    }

    hide()
    lifecycle.addObserver(object : DefaultLifecycleObserver {
        override fun onResume(owner: LifecycleOwner) {
            if (isFinishing || !Volumes.granted(app) || changes.value != bound) {
                retire()
                return
            }
            setActive(true)
            content.visibility = View.VISIBLE
            if (addedSecure) {
                window.clearFlags(FLAG_SECURE)
                addedSecure = false
            }
        }

        override fun onPause(owner: LifecycleOwner) = hide()
        override fun onStop(owner: LifecycleOwner) = setActive(false)
    })
    // Remain subscribed while paused. A quick regrant cannot resume an earlier read.
    lifecycleScope.launch {
        changes.first { it != bound }
        retire()
    }
}
