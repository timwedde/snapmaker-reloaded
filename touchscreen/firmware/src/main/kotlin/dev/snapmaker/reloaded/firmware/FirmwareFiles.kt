package dev.snapmaker.reloaded.firmware

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

data class FirmwareFile(val path: Path, val directory: Boolean)

/** One folder at a time, including on read-only media. Recheck containment when opening. */
class FirmwareFiles(root: Path) {
    val root = root.toRealPath()

    private fun checked(path: Path): Path {
        require(!Files.isSymbolicLink(path))
        return path.toRealPath().also { require(it.startsWith(root)) }
    }

    fun list(directory: Path = root, includeManifest: Boolean = false): List<FirmwareFile> =
        Files.newDirectoryStream(checked(directory)).use { entries ->
            entries.asSequence().filterNot { it.fileName.toString().startsWith(".") }.mapNotNull { path ->
                when {
                    Files.isDirectory(path, NOFOLLOW_LINKS) -> FirmwareFile(path, true)
                    (path.fileName.toString().endsWith(".bin", true) ||
                        includeManifest && path.fileName.toString() == "manifest.json") &&
                        Files.isRegularFile(path, NOFOLLOW_LINKS) ->
                        FirmwareFile(path, false)
                    else -> null
                }
            }.sortedWith(compareBy<FirmwareFile> { !it.directory }.thenBy { it.path.fileName.toString().lowercase() }).toList()
        }

    fun inspect(path: Path, progress: (Int) -> Unit, checkCancelled: () -> Unit): FirmwareBundle {
        val file = checked(path)
        require(Files.isRegularFile(file, NOFOLLOW_LINKS))
        return FirmwareBundleReader.inspect(file, progress, checkCancelled)
    }
}
