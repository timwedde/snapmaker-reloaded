package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.runtime.Immutable
import dev.snapmaker.reloaded.jobs.WorkType
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

@Immutable
data class SourceEntry(val path: Path, val directory: Boolean, val size: Long, val modified: Long, val fileKey: Any?) {
    fun visibleFor(type: WorkType) = directory || WorkType.fromFileName(path.fileName.toString()) == type
}

/** File operations confined to the explicitly selected volume. No controller access. */
object SourceFiles {
    private fun resolve(root: Path, path: Path): Path {
        val base = root.toRealPath()
        val resolved = path.toRealPath()
        require(resolved.startsWith(base)) { "File is outside the selected storage volume" }
        return resolved
    }

    fun list(root: Path, directory: Path): List<SourceEntry> {
        resolve(root, directory)
        // Retain the OS volume spelling for parent navigation, after checking its
        // real containment. A mounted source root may itself be a symlink.
        val selected = directory.toAbsolutePath().normalize()
        return Files.list(selected).use { paths ->
            paths.iterator().asSequence().map { path ->
                val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                SourceEntry(path, attributes.isDirectory, attributes.size(), attributes.lastModifiedTime().toMillis(), attributes.fileKey()) to attributes.isRegularFile
            }.filter { (entry, regular) ->
                val name = entry.path.fileName.toString()
                !name.startsWith(".") && !(entry.directory && (name.startsWith("System Volume") || name == "LOST.DIR")) &&
                    (entry.directory || regular && isGcode(name))
            }
                .map { it.first }.toList().asReversed()
        }
    }

    fun validName(name: String): Boolean = name.isNotBlank() && name == name.trim() &&
        name !in listOf(".", "..") && name.none { it == '/' || it == '\\' || it.code < 32 } &&
        name.toByteArray(Charsets.UTF_8).size <= 127 && isGcode(name)

    private fun mutationTarget(root: Path, file: Path): Path {
        require(!Files.isSymbolicLink(file)) { "Symbolic links cannot be modified" }
        val selected = resolve(root, file)
        require(Files.isRegularFile(selected, NOFOLLOW_LINKS) && isGcode(selected.fileName.toString())) { "Select a G-code file" }
        return selected
    }

    fun rename(root: Path, file: Path, name: String) {
        require(validName(name)) { "Invalid G-code filename" }
        val selected = mutationTarget(root, file)
        require(WorkType.fromFileName(name) == WorkType.fromFileName(selected.fileName.toString())) { "Keep the original job type" }
        val destination = selected.resolveSibling(name)
        if (destination == selected) return
        require(!Files.exists(destination, NOFOLLOW_LINKS)) { "A file with this name already exists" }
        Files.move(selected, destination)
    }

    /** Enumerate only items visible for the selected head, even when selecting a folder on mixed-use media. */
    fun expand(root: Path, entries: List<SourceEntry>, type: WorkType, checkActive: () -> Unit = {}): List<SourceEntry> {
        val pending = ArrayDeque(entries)
        val result = mutableListOf<SourceEntry>()
        while (pending.isNotEmpty()) {
            checkActive()
            val entry = pending.removeFirst()
            require(entry.visibleFor(type)) { "Wrong job type for selection" }
            val path = entry.path
            require(!Files.isSymbolicLink(path) && resolve(root, path) != root.toRealPath()) { "Invalid selection" }
            verify(root, entry)
            if (entry.directory) {
                pending.addAll(list(root, path).filter { it.visibleFor(type) })
            }
            result.add(entry)
        }
        return result
    }

    internal fun verify(root: Path, entry: SourceEntry) {
        require(!Files.isSymbolicLink(entry.path))
        val selected = if (entry.directory) resolve(root, entry.path) else mutationTarget(root, entry.path)
        val attributes = Files.readAttributes(selected, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        require(attributes.isDirectory == entry.directory && attributes.fileKey() == entry.fileKey &&
            attributes.size() == entry.size && attributes.lastModifiedTime().toMillis() == entry.modified) {
            "File changed on USB. Select it again."
        }
    }

    fun remove(root: Path, entries: List<SourceEntry>, type: WorkType) {
        for (entry in expand(root, entries, type).asReversed()) {
            if (!entry.directory) {
                verify(root, entry)
                Files.delete(mutationTarget(root, entry.path))
            }
            else try {
                val attributes = Files.readAttributes(entry.path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                require(attributes.isDirectory && attributes.fileKey() == entry.fileKey)
                val directory = resolve(root, entry.path)
                require(directory != root.toRealPath())
                Files.delete(directory)
            } catch (_: java.nio.file.DirectoryNotEmptyException) {
                // Leave hidden files and unrelated data intact.
            }
        }
    }

    fun metadata(root: Path, file: Path, checkActive: () -> Unit = {}): dev.snapmaker.reloaded.jobs.JobMetadata =
        open(root, file).use { dev.snapmaker.reloaded.jobs.JobMetadataReader.read(it, checkActive) }

    fun isGcode(name: String) = WorkType.fromFileName(name) != null

    fun open(root: Path, file: Path): InputStream {
        val selected = resolve(root, file)
        require(isGcode(selected.fileName.toString())) { "Select a supported job file" }
        val before = Files.readAttributes(selected, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        require(before.isRegularFile) { "Selected source is not a regular file" }
        return object : FilterInputStream(Files.newInputStream(selected, NOFOLLOW_LINKS)) {
            private var closed = false
            override fun close() {
                if (closed) return
                closed = true
                super.close()
                val after = Files.readAttributes(selected, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                check(after.isRegularFile && before.size() == after.size() &&
                    before.lastModifiedTime() == after.lastModifiedTime() && before.fileKey() == after.fileKey()) {
                    "Source file changed during import; select it again"
                }
            }
        }
    }
}

internal enum class StorageSpace { ENOUGH, LOW, INSUFFICIENT }

internal fun storageSpace(available: Long, needed: Long) = when {
    available < needed -> StorageSpace.INSUFFICIENT
    available - needed < 300L * 1024 * 1024 -> StorageSpace.LOW
    else -> StorageSpace.ENOUGH
}
