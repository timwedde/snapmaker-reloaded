package dev.snapmaker.reloaded.touchscreen

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import java.util.concurrent.ConcurrentHashMap

enum class StockSound(val resource: Int) {
    CLICK(R.raw.stock_sound_click),
    SWITCH(R.raw.stock_sound_switch),
    PROCEDURE_COMPLETE(R.raw.stock_sound_procedure_complete),
    DIALOG_TIP(R.raw.stock_sound_dialog_tip),
}

/** Stock samples and media-volume behavior from BaseAppService and SoundUtil. */
class StockSounds(context: Context) {
    private val pool = SoundPool.Builder().setMaxStreams(5).setAudioAttributes(AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()).build()
    private val loaded = ConcurrentHashMap.newKeySet<Int>()
    private val samples: Map<StockSound, Int>

    init {
        pool.setOnLoadCompleteListener { _, sample, status -> if (status == 0) loaded += sample }
        samples = StockSound.entries.associateWith { pool.load(context.applicationContext, it.resource, 1) }
    }

    fun play(sound: StockSound): Int {
        val sample = samples.getValue(sound)
        return if (sample in loaded) pool.play(sample, 1f, 1f, 1, 0, 1f) else 0
    }

    fun stop(stream: Int) { if (stream != 0) pool.stop(stream) }
}

/** Call only on accepted actions, so disabled controls and cancelled taps stay silent. */
@Composable
fun stockClick(action: () -> Unit, sound: StockSound = StockSound.CLICK): () -> Unit {
    val sounds = (LocalContext.current.applicationContext as? ArtisanApplication)?.sounds
    val currentAction by rememberUpdatedState(action)
    val currentSound by rememberUpdatedState(sound)
    return remember(sounds) { { sounds?.play(currentSound); currentAction() } }
}

@Composable
fun stockSwitch(action: (Boolean) -> Unit): (Boolean) -> Unit {
    val sounds = (LocalContext.current.applicationContext as? ArtisanApplication)?.sounds
    val currentAction by rememberUpdatedState(action)
    return remember(sounds) { { value -> sounds?.play(StockSound.SWITCH); currentAction(value) } }
}
