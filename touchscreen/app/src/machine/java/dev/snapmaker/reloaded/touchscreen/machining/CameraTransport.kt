package dev.snapmaker.reloaded.touchscreen.machining

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import dev.snapmaker.reloaded.touchscreen.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

internal val cameraAvailable = true

internal suspend fun cameraCapture(context: Context, address: String, mode: CameraMode = CameraMode.SNAPSHOT, quality: Int = 10): ByteArray {
    if (Build.VERSION.SDK_INT >= 31) {
        check(context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
            context.getString(R.string.camera_permission)
        }
    }
    val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
    check(adapter != null && adapter.isEnabled) { context.getString(R.string.camera_enable) }
    val service = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    val device = adapter.getRemoteDevice(address)
    return withTimeoutOrNull(30_000) {
        coroutineScope {
            // Closing the socket interrupts both blocking connect and read before joining the worker.
            device.createRfcommSocketToServiceRecord(service).use { socket ->
                async(Dispatchers.IO) {
                    socket.connect()
                    CameraSstp.capture(socket.inputStream, socket.outputStream, mode, quality)
                }.await()
            }
        }
    } ?: error(context.getString(R.string.camera_timeout))
}
