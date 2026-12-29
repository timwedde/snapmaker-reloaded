package dev.snapmaker.reloaded.touchscreen.jobs

import android.os.FileObserver
import java.nio.file.Path

/** Observe completed writes and directory membership, not reads or every write fragment. */
internal fun observeDirectory(directory: Path, changed: (String?) -> Unit): FileObserver {
    val events = FileObserver.CREATE or FileObserver.DELETE or FileObserver.MOVED_FROM or
        FileObserver.MOVED_TO or FileObserver.CLOSE_WRITE or FileObserver.DELETE_SELF or FileObserver.MOVE_SELF
    return object : FileObserver(directory.toFile(), events) {
        override fun onEvent(event: Int, path: String?) {
            if (event and events != 0) changed(path)
        }
    }.apply { startWatching() }
}
