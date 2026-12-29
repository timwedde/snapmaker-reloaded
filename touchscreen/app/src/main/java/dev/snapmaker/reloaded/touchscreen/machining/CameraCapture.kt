package dev.snapmaker.reloaded.touchscreen.machining

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.controller.MotionAxis
import dev.snapmaker.reloaded.protocol.MachineInformationCommands
import dev.snapmaker.reloaded.protocol.ReadOnlyCommands
import dev.snapmaker.reloaded.protocol.ModuleInfo
import dev.snapmaker.reloaded.touchscreen.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

internal data class CameraPhoto(val bitmap: Bitmap, val corners: List<CameraPoint>, val referenceKey: String)

internal suspend fun MachiningMachine.takeCameraPhoto(context: Context, wire: ControllerSession,
    mode: CameraMode = CameraMode.SNAPSHOT): CameraPhoto = cameraPhoto(context, wire, head, mode) { guard() }

internal suspend fun cameraPhoto(context: Context, wire: ControllerSession, head: ModuleInfo,
    mode: CameraMode, quality: Int = 10, guard: () -> Unit): CameraPhoto {
    check(head.deviceId in cameraHeads)
    val dimensions = wire.query(ReadOnlyCommands.machineDimensions())
    val corners = cameraCorners(dimensions.length(MotionAxis.X), dimensions.length(MotionAxis.Y))
    // toolhead_laser.cpp sends a separate report_bt_mac request after the 12:01 ACK.
    val query = MachineInformationCommands.laserStatus(head.key)
    var sent = 0L
    val status = query.decodeResponse(wire.request(query.commandSet, query.commandId, query.payload) {
        guard()
        sent = System.nanoTime()
    })
    check(status.outputZero())
    val report = withTimeoutOrNull(3000) {
        wire.laserCameraReports.first {
            it != null && it.receivedAtNanos > sent && it.records.singleOrNull()?.key == head.key
        }
    }
    val address = checkNotNull(report?.records?.single()?.address) { context.getString(R.string.camera_address) }
    guard()
    val bitmap = withContext(Dispatchers.IO) {
        val bytes = try {
            cameraCapture(context, address, mode, quality)
        } catch (e: IOException) {
            throw IOException(context.getString(R.string.camera_failed), e)
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        check(bounds.outWidth in 1..4096 && bounds.outHeight in 1..4096 &&
            bounds.outWidth.toLong() * bounds.outHeight <= 4_000_000) { context.getString(R.string.camera_failed) }
        val image = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size)) {
            context.getString(R.string.camera_failed)
        }
        // Both IDs use the A400 calibration screen and its clockwise rotation.
        val rotated = Bitmap.createBitmap(image, 0, 0, image.width, image.height, Matrix().apply { postRotate(90f) }, true)
        if (rotated !== image) image.recycle()
        rotated
    }
    try {
        guard()
    } catch (failure: Throwable) {
        bitmap.recycle()
        throw failure
    }
    return CameraPhoto(bitmap, corners, "${head.deviceId}-${head.serialNumber}-$address-${bitmap.width}x${bitmap.height}")
}
