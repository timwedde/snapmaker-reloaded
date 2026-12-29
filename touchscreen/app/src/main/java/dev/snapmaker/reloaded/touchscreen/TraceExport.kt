package dev.snapmaker.reloaded.touchscreen

import android.content.Context
import android.os.Environment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** Atomically exports a SACP trace file into public app-external Documents storage. */
internal suspend fun exportTraceFile(context: Context, source: Path): Path = runInterruptible(Dispatchers.IO) {
    val external = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)
        ?: error("External files storage is unavailable")
    val directory = external.toPath().resolve("traces")
    Files.createDirectories(directory)
    val destination = directory.resolve(source.fileName)
    val temporary = Files.createTempFile(directory, ".export-", ".partial")
    try {
        Files.copy(source, temporary, REPLACE_EXISTING)
        Files.move(temporary, destination, ATOMIC_MOVE, REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(temporary)
    }
    destination
}
