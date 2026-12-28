package com.wangfind.android.ui

import android.animation.ValueAnimator
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer

/** Animate only the incoming composition. No outgoing file list remains visible or clickable. */
@Composable
internal fun Modifier.enterMotion(
    destination: Any,
    initial: Boolean = false,
    duration: Int = MotionTokens.standard,
): Modifier {
    val progress = remember { Animatable(1f) }
    val started = remember { booleanArrayOf(initial) }
    LaunchedEffect(destination) {
        if (started[0] && ValueAnimator.areAnimatorsEnabled()) {
            progress.snapTo(0f)
            progress.animateTo(1f, tween(duration))
        } else progress.snapTo(1f)
        started[0] = true
    }
    return graphicsLayer {
        alpha = .86f + .14f * progress.value
        translationY = SpacingTokens.sm.toPx() * (1f - progress.value)
    }
}
