package dev.snapmaker.reloaded.touchscreen

import android.app.Application
import android.content.Intent
import android.os.Environment
import android.os.FileObserver
import java.io.File
import java.nio.file.Path
import org.robolectric.annotation.Implements
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.RealObject
import android.os.Process
import android.os.storage.StorageManager
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import dev.snapmaker.reloaded.touchscreen.jobs.JobLibraryViewModel
import dev.snapmaker.reloaded.touchscreen.jobs.StorageBrowserViewModel
import dev.snapmaker.reloaded.touchscreen.jobs.StorageSpace
import dev.snapmaker.reloaded.touchscreen.jobs.storageSpace
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowEnvironment
import org.robolectric.shadows.StorageVolumeBuilder
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], shadows = [DirectoryEvents::class])
class AutomaticStorageTest {
    @Test fun previewChecksTheSpaceRemainingAfterImport() {
        val fileSize = 100L * 1024 * 1024
        val reserve = 300L * 1024 * 1024
        assertEquals(StorageSpace.INSUFFICIENT, storageSpace(fileSize - 1, fileSize))
        assertEquals(StorageSpace.LOW, storageSpace(fileSize + reserve - 1, fileSize))
        assertEquals(StorageSpace.ENOUGH, storageSpace(fileSize + reserve, fileSize))
    }

    @Test fun mountedDriveAndDirectoryChangesUpdateWithoutManualReload() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val manager = shadowOf(app.getSystemService(StorageManager::class.java))
        manager.resetStorageVolumeList()
        ShadowEnvironment.setIsExternalStorageLegacy(true)
        val root = Files.createTempDirectory("automatic-usb")
        val model = StorageBrowserViewModel(app)
        val store = ViewModelStore().apply { put("browser", model) }
        try {
            model.observe()
            awaitMainState { !model.state.value.busy }
            assertNull(model.state.value.source)
            manager.addStorageVolume(StorageVolumeBuilder("usb", root.toFile(), "USB", Process.myUserHandle(),
                Environment.MEDIA_MOUNTED).setIsRemovable(true).setIsEmulated(false).build())
            app.sendBroadcast(Intent("android.os.storage.action.VOLUME_STATE_CHANGED")
                .putExtra("android.os.storage.extra.VOLUME_STATE", 2))
            awaitMainState { !model.state.value.busy && model.state.value.source?.root == root }
            assertEquals(root, model.state.value.directory)
            val file = Files.write(root.resolve("part.gcode"), "G1 X1\n".toByteArray())
            DirectoryEvents.emit(file, FileObserver.CLOSE_WRITE)
            awaitMainState { model.state.value.entries.any { it.path == file } }
            val folder = Files.createDirectory(root.resolve("subfolder"))
            DirectoryEvents.emit(folder, FileObserver.CREATE)
            awaitMainState { !model.state.value.busy && model.state.value.entries.any { it.path == folder } }
            model.enter(model.state.value.entries.single { it.path == folder })
            awaitMainState { !model.state.value.busy && model.state.value.directory == folder }
            model.up()
            awaitMainState { !model.state.value.busy && model.state.value.directory == root }
            model.up() // Root has no synthetic drive-picker parent.
            assertEquals(root, model.state.value.directory)
            Files.delete(file)
            Files.delete(folder)
            DirectoryEvents.emit(folder, FileObserver.DELETE)
            awaitMainState { !model.state.value.busy && model.state.value.entries.isEmpty() }
            manager.resetStorageVolumeList()
            app.sendBroadcast(Intent("android.os.storage.action.VOLUME_STATE_CHANGED")
                .putExtra("android.os.storage.extra.VOLUME_STATE", 0))
            awaitMainState { !model.state.value.busy && model.state.value.source == null }
        } finally { store.clear(); root.toFile().deleteRecursively() }
    }

    @Test fun externallyCommittedAndRemovedJobsUpdateTheLibraryAutomatically() {
        val app = ApplicationProvider.getApplicationContext<ArtisanApplication>()
        val model = JobLibraryViewModel(app)
        val store = ViewModelStore().apply { put("library", model) }
        try {
            awaitMainState { !model.state.value.busy }
            val stored = app.jobImporter.import("uploaded.gcode", { "G1 X1\n".byteInputStream() })
            DirectoryEvents.emit(stored.directory, FileObserver.MOVED_TO)
            awaitMainState { !model.state.value.busy && model.state.value.jobs.any { it.id == stored.id } }
            val hidden = stored.directory.resolveSibling(".removed-test")
            Files.move(stored.directory, hidden)
            DirectoryEvents.emit(stored.directory, FileObserver.MOVED_FROM)
            awaitMainState { !model.state.value.busy && model.state.value.jobs.none { it.id == stored.id } }
            assertNull(model.state.value.error)
        } finally { store.clear() }
    }

    @Test fun printImportPublishesOnlySuccessfulArtifactsAndConsumptionIsOnceOnly() {
        val app = ApplicationProvider.getApplicationContext<ArtisanApplication>()
        val model = JobLibraryViewModel(app)
        val store = ViewModelStore().apply { put("library", model) }
        val root = Files.createTempDirectory("usb-print")
        try {
            awaitMainState { !model.state.value.busy }
            model.importForPrint(root, root.resolve("missing.gcode"), dev.snapmaker.reloaded.controller.BedHeatMode.CENTER)
            awaitMainState { !model.state.value.busy }
            assertNotNull(model.state.value.error)
            assertNull(model.state.value.pendingPrint)
            val source = Files.write(root.resolve("part.gcode"), "G1 X1\n".toByteArray())
            model.importForPrint(root, source, dev.snapmaker.reloaded.controller.BedHeatMode.CENTER)
            awaitMainState { !model.state.value.busy }
            val request = requireNotNull(model.state.value.pendingPrint)
            assertEquals(dev.snapmaker.reloaded.controller.BedHeatMode.CENTER, request.bedMode)
            assertArrayEquals(Files.readAllBytes(source), Files.readAllBytes(request.job.directory.resolve("original.gcode")))
            model.consumePrintRequest()
            assertNull(model.state.value.pendingPrint)
            model.consumePrintRequest()
            assertNull(model.state.value.pendingPrint)
        } finally { store.clear(); root.toFile().deleteRecursively() }
    }
}

// Deliver Android events directly. The host WatchService polls every two seconds on macOS
// and cannot distinguish a completed write from the creation of a file.
@Implements(FileObserver::class)
class DirectoryEvents {
    @RealObject private lateinit var observer: FileObserver
    private lateinit var directory: Path
    private var mask = 0

    @Implementation fun __constructor__(file: File, events: Int) {
        directory = file.toPath()
        mask = events
    }

    @Implementation fun startWatching() { watching[directory] = this }
    @Implementation fun stopWatching() { watching.remove(directory, this) }

    companion object {
        private val watching = java.util.concurrent.ConcurrentHashMap<Path, DirectoryEvents>()
        fun emit(path: Path, event: Int) {
            val listener = checkNotNull(watching[path.parent])
            check(listener.mask and event != 0)
            listener.observer.onEvent(event, path.fileName.toString())
        }
    }
}
