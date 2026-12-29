package dev.snapmaker.reloaded.touchscreen.machining

import android.content.Context
import android.graphics.Bitmap
import androidx.core.graphics.createBitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import java.io.ByteArrayOutputStream

internal const val cameraAvailable = true

/** Synthetic calibration target. The shared capture path rotates it clockwise before detection. */
@Suppress("UNUSED_PARAMETER")
internal suspend fun cameraCapture(context: Context, address: String, mode: CameraMode = CameraMode.SNAPSHOT, quality: Int = 10): ByteArray {
    val image = createBitmap(800, 800, Bitmap.Config.ARGB_8888)
    try {
        val canvas = Canvas(image)
        canvas.drawColor(Color.WHITE)
        canvas.drawRect(300f, 300f, 500f, 500f, Paint().apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
            color = Color.BLACK
        })
        return ByteArrayOutputStream().use {
            check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            it.toByteArray()
        }
    } finally { image.recycle() }
}
