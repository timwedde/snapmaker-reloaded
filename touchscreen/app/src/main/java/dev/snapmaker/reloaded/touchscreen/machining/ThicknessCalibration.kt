package dev.snapmaker.reloaded.touchscreen.machining

import android.content.Context
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.controller.LaserCommands
import dev.snapmaker.reloaded.protocol.ModuleInfo
import dev.snapmaker.reloaded.touchscreen.R
import kotlinx.coroutines.*

private fun ModuleInfo.thicknessKey(): String {
    require(deviceId == 14 && serialNumber != 0L)
    return "thickness-$serialNumber"
}

private suspend fun CameraMotion.sample(context: Context, x: Double, y: Double, z: Double): Double {
    position(x, y, z, 1800)
    val photo = withLight(0) {
        try {
            check(wire.immediateCommand(LaserCommands.focusAssistLight(head.key, true)) { guard() } == 0)
            cameraPhoto(context, wire, head, CameraMode.THICKNESS, guard = ::guard)
        } finally {
            withContext(NonCancellable) {
                check(wire.immediateCommand(LaserCommands.focusAssistLight(head.key, false)) == 0)
            }
        }
    }
    val image = photo.bitmap
    return try {
        withContext(Dispatchers.Default) {
            val width = image.width
            val height = image.height / 5
            val pixels = IntArray(width * height)
            image.getPixels(pixels, 0, width, 0, image.height * 2 / 5, width, height)
            for (i in pixels.indices) {
                val p = pixels[i]
                pixels[i] = (213 * (p shr 16 and 255) + 715 * (p shr 8 and 255) + 72 * (p and 255) + 500) / 1000
            }
            checkNotNull(thicknessSpot(width, pixels)) { context.getString(R.string.thickness_no_spot) }
        }
    } finally { image.recycle() }
}

internal suspend fun measureThickness(context: Context, wire: ControllerSession, head: ModuleInfo,
    x: Double? = null, y: Double? = null, guard: () -> Unit): Double {
    val params = checkNotNull(context.cameraPrefs().getString(head.thicknessKey(), null)) {
        context.getString(R.string.thickness_required)
    }.split(',').map(String::toDouble)
    val camera = CameraMotion(wire, head, guard)
    camera.prepare()
    val spot = camera.sample(context, x ?: camera.centerX + 70, y ?: camera.centerY - 8, 170.0)
    camera.guard()
    return ThicknessReference(params[0], params[1]).millimeters(spot).also {
        check(it > 0) { context.getString(R.string.thickness_no_spot) }
    }
}

@Composable
internal fun ThicknessCalibration(machine: MachiningMachine, verified: (() -> Unit)? = null) {
    val context = LocalContext.current
    val verificationFailed = stringResource(R.string.thickness_verify_failed)
    val panel = rememberCoroutineScope()
    var result by remember(machine) { mutableStateOf(false) }
    Text(stringResource(R.string.thickness_instructions))
    LaserAction(machine, stringResource(R.string.ms_guide_a400_thickness_m_calibration_title),
        stringResource(R.string.thickness_confirm), machine.canAdjustLaser()) { wire ->
        result = false
        val key = machine.head.thicknessKey()
        val camera = CameraMotion(wire, machine.head) { check(panel.isActive); machine.guard() }
        camera.prepare()
        suspend fun read(z: Double) = camera.sample(context, camera.centerX + 70, camera.centerY - 8, z)
        val s1 = read(170.0)
        val s2 = read(150.0)
        val verification = read(170.0)
        camera.guard()
        check(ThicknessReference(s1, s2).verified(verification)) { verificationFailed }
        withContext(Dispatchers.IO) { context.saveCameraSetting(key, "$s1,$s2") }
        if (panel.isActive) {
            result = true
            verified?.invoke()
        }
    }
    if (result) Text(stringResource(R.string.thickness_saved))
}
