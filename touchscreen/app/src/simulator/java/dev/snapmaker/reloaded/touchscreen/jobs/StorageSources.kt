package dev.snapmaker.reloaded.touchscreen.jobs

import android.app.Application
import java.nio.file.Files

/** The same browser reads a fixture volume; simulator runs never require a system picker. */
internal object StorageSources {
    const val requiresPermission = false
    fun discover(application: Application): List<RemovableSource> {
        val root = application.filesDir.toPath().resolve("usb")
        if (!Files.isDirectory(root)) return emptyList()
        return listOf(RemovableSource("USB", root))
    }
}
