package dev.snapmaker.reloaded.touchscreen.jobs

import android.annotation.SuppressLint
import android.app.Application
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import java.io.File

internal object StorageSources {
    const val requiresPermission = true
    // Lint uses the latest OS restriction table; this call is only made on Android 10.
    @SuppressLint("SoonBlockedPrivateApi", "DiscouragedPrivateApi", "PrivateApi")
    fun discover(application: Application): List<RemovableSource> {
        check(Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
            "Removable drive browsing requires the Artisan’s Android 10 storage interface."
        }
        check(Environment.isExternalStorageLegacy()) {
            "Direct storage access is unavailable. Reinstall the application with its Android 10 storage configuration."
        }
        val manager = application.getSystemService(StorageManager::class.java)
            ?: error("Storage service is unavailable")
        // Android 10 exposes this member on the non-SDK greylist with no target cutoff.
        // Use the reported path. The Artisan exposes raw media_rw roots, requiring
        // the machine manifest's platform-granted WRITE_MEDIA_STORAGE permission.
        val pathFile = try { StorageVolume::class.java.getDeclaredMethod("getPathFile") }
        catch (failure: ReflectiveOperationException) {
            throw IllegalStateException("This Android 10 system does not expose removable drive paths", failure)
        }
        return manager.storageVolumes.filter {
            it.isRemovable && !it.isEmulated &&
                it.state in setOf(Environment.MEDIA_MOUNTED, Environment.MEDIA_MOUNTED_READ_ONLY)
        }.map { volume ->
            val root = try { pathFile.invoke(volume) as? File }
            catch (failure: ReflectiveOperationException) {
                throw IllegalStateException("Could not obtain the path for ${volume.getDescription(application)}", failure)
            } ?: error("No path is available for ${volume.getDescription(application)}")
            RemovableSource(volume.getDescription(application), root.toPath().toAbsolutePath().normalize())
        }
    }
}
