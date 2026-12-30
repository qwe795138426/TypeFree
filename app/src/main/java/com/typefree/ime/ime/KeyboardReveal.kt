package com.typefree.ime.ime

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp

/** One live layer only: outgoing keys must never intercept taps. No layout animation. */
@Composable
internal fun Modifier.keyboardReveal(key: Any, preview: Boolean = false): Modifier {
    val progress = remember(key) { Animatable(0f) }
    LaunchedEffect(progress) {
        progress.animateTo(1f, tween(if (preview) 115 else 245, easing = LinearOutSlowInEasing))
    }
    return graphicsLayer {
        val remaining = 1f - progress.value
        alpha = 1f - (if (preview) .18f else .32f) * remaining
        if (preview) {
            scaleX = 1f - .08f * remaining
            scaleY = scaleX
            translationY = 3.dp.toPx() * remaining
        }
    }
}
