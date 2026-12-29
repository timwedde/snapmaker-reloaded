package dev.snapmaker.reloaded.touchscreen.jobs

import dev.snapmaker.reloaded.jobs.WorkType
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** Display paths only. USB names never become filesystem paths inside the private job store. */
data class LocalFolder(val type: WorkType, val path: String, val modified: Long) {
    init { require(path.isNotEmpty() && validFolder(path)) }
}

internal class LocalFolders(private val root: Path) {
    private val index = root.resolve(".folders")

    fun read(): List<LocalFolder> {
        if (Files.notExists(index)) return emptyList()
        return Files.readAllLines(index).map {
            val (type, time, path) = it.split('\t', limit = 3)
            LocalFolder(WorkType.valueOf(type), path, time.toLong())
        }
    }

    fun write(folders: List<LocalFolder>) {
        Files.createDirectories(root)
        val stage = Files.createTempFile(root, ".folders-", ".tmp")
        try {
            Files.write(stage, folders.map { "${it.type}\t${it.modified}\t${it.path}" })
            Files.move(stage, index, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally { Files.deleteIfExists(stage) }
    }
}
