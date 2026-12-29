package dev.snapmaker.reloaded.touchscreen.motion

import android.graphics.Canvas
import androidx.compose.animation.core.withInfiniteAnimationFrameMillis
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.InfiniteAnimationPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay

/** Keep frame updates in the drawing phase. Each guide uses a 640 × 480 drawing board. */
@Composable
internal fun Motion(modifier: Modifier, durationMs: Int, render: Canvas.(Float, Float, Float) -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var phase by remember(durationMs) { mutableFloatStateOf(0f) }
    LaunchedEffect(lifecycle, durationMs) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val paceFrames = coroutineContext[InfiniteAnimationPolicy] == null
            val start = withInfiniteAnimationFrameMillis { it } - (phase * durationMs).toLong()
            var last = -1L
            while (true) {
                val elapsed = withInfiniteAnimationFrameMillis { it } - start
                // Limit redraws to 24 fps even when the display runs at 60 Hz.
                val frame = elapsed * 24 / 1000
                if (frame != last) {
                    phase = (elapsed % durationMs).toFloat() / durationMs
                    last = frame
                }
                if (paceFrames) delay(42)
            }
        }
    }
    Canvas(modifier.graphicsLayer()) { drawContext.canvas.nativeCanvas.render(phase, size.width, size.height) }
}
