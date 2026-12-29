package dev.snapmaker.reloaded.touchscreen.machining

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.util.AtomicFile
import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.protocol.ModuleInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream

private fun ModuleInfo.cameraId(): String {
    require(deviceId in cameraHeads && status == 2 && serialNumber != 0L)
    return "$deviceId-$serialNumber"
}

internal fun Context.cameraPrefs() = getSharedPreferences("camera-references", Context.MODE_PRIVATE)

// Only acknowledge calibration writes after the preference is durable.
@SuppressLint("UseKtx")
internal fun Context.saveCameraSetting(key: String, value: String) {
    check(cameraPrefs().edit().putString(key, value).commit())
}

internal fun Context.cameraVector(head: ModuleInfo): List<Double> =
    cameraPrefs().getString("vector-${head.cameraId()}", null)?.split(',')?.map(String::toDouble)
        ?: listOf(265.0, 205.0, if (head.deviceId == 14) 330.0 else 170.0)

internal fun Context.saveCameraVector(head: ModuleInfo, x: Double, y: Double, z: Double) {
    require(x in 0.0..407.0 && y in 0.0..407.0 && z in 0.0..420.0)
    saveCameraSetting("vector-${head.cameraId()}", "$x,$y,$z")
}

internal fun Context.cameraGeometry(head: ModuleInfo): String? =
    cameraPrefs().getString("geometry-${head.cameraId()}", null)

internal fun Context.saveCameraGeometry(head: ModuleInfo, json: String) {
    val corners = JSONObject(json).getJSONArray("corners")
    val first = corners.getJSONObject(0)
    val expected = cameraCorners((first.getDouble("x") + 50) * 2, (first.getDouble("y") - 50) * 2)
    require(expected.all { it.x in 0..407 && it.y in 0..407 })
    val points = requireNotNull(readCameraReference(json, expected, 4096, 4096))
    saveCameraSetting("geometry-${head.cameraId()}", cameraReference(points, expected))
}

private fun Context.photoFile(head: ModuleInfo) = AtomicFile(filesDir.resolve("camera-${head.cameraId()}.jpg"))

internal fun Context.cameraCalibrationPhoto(head: ModuleInfo): ByteArray? =
    photoFile(head).let { if (it.baseFile.exists()) it.readFully() else null }

private fun Bitmap.jpeg() = ByteArrayOutputStream().use {
    check(compress(Bitmap.CompressFormat.JPEG, 100, it))
    it.toByteArray()
}

internal suspend fun Context.saveCalibrationPhoto(head: ModuleInfo, photo: CameraPhoto) = withContext(Dispatchers.IO) {
    val file = photoFile(head)
    val stream = file.startWrite()
    try {
        stream.write(photo.bitmap.jpeg())
        file.finishWrite(stream)
    } catch (failure: Throwable) {
        file.failWrite(stream)
        throw failure
    }
}

internal suspend fun captureRemote(context: Context, wire: ControllerSession, head: ModuleInfo,
    quality: Int, guard: () -> Unit): ByteArray {
    val shot = cameraPhoto(context, wire, head, CameraMode.REMOTE, quality, guard)
    return try { withContext(Dispatchers.IO) { shot.bitmap.jpeg() } }
    finally { shot.bitmap.recycle() }
}
