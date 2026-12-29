package dev.snapmaker.reloaded.touchscreen.jobs

import android.media.AudioAttributes
import android.media.SoundPool
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.snapmaker.reloaded.touchscreen.R

/** Stock alarm follows the visible emergency screen; release and disposal stop playback. */
@Composable
internal fun EmergencyStopAlarm(pressed: Boolean) {
    if (!pressed) return
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(context, lifecycle) {
        val pool = SoundPool.Builder().setMaxStreams(1).setAudioAttributes(AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()).build()
        var loaded = false
        var stream = 0
        var sample = 0
        fun play() {
            if (loaded && stream == 0 && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
                stream = pool.play(sample, 1f, 1f, 1, -1, 1f)
        }
        pool.setOnLoadCompleteListener { _, _, status -> loaded = status == 0; play() }
        sample = pool.load(context, R.raw.emergency_stop_alarm, 1)
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) play()
            else if (event == Lifecycle.Event.ON_PAUSE) { pool.stop(stream); stream = 0 }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            pool.setOnLoadCompleteListener(null)
            pool.release()
        }
    }
}
