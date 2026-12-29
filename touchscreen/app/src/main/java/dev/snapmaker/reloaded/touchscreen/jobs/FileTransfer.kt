package dev.snapmaker.reloaded.touchscreen.jobs

import dev.snapmaker.reloaded.jobs.WorkType
import dev.snapmaker.reloaded.touchscreen.ArtisanApplication
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.jobs.JobArtifact
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.io.FilterInputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.Paths
import java.security.MessageDigest

// Both the FAT32 mount and private library must fit without evicting other apps’ cached files.
@android.annotation.SuppressLint("UsableSpace")
internal fun freeSpace(directory: java.io.File) = directory.usableSpace

internal class CopyPrompt(val collisions: List<String>, val lowSpace: Boolean) {
    val approved = kotlinx.coroutines.CompletableDeferred<Unit>()
}

internal data class CopyProgress(val toUsb: Boolean, val completed: Int = 0, val total: Int = 0,
    val bytes: Long = 0, val size: Long = 0, val done: Boolean = false, val error: String? = null, val prompt: CopyPrompt? = null)

/** A folder is a display path in Local. Job and recovery identities remain flat UUIDs. */
internal fun validFolder(folder: String) = folder.isEmpty() || folder.split('/').all {
    it.isNotBlank() && !it.startsWith('.') && '\\' !in it && it.none(Char::isISOControl)
}

internal class FileTransfer(private val app: ArtisanApplication, private val checkActive: () -> Unit,
    private val progress: (CopyProgress) -> Unit,
    private val confirm: (CopyPrompt) -> Unit = { throw IllegalArgumentException(app.getString(R.string.files_copy_exists, it.collisions.firstOrNull().orEmpty())) },
    private val verifyVolume: () -> Unit = checkActive) {
    private var current = CopyProgress(false)
    private var bytes = 0L

    private fun begin(toUsb: Boolean, total: Int, size: Long, destination: Path, collisions: List<String>) {
        require(total != 0) { app.getString(R.string.files_copy_no_gcode) }
        val space = storageSpace(freeSpace(destination.toFile()), size)
        require(space != StorageSpace.INSUFFICIENT) { app.getString(R.string.files_copy_no_space) }
        val low = !toUsb && space == StorageSpace.LOW
        if (collisions.isNotEmpty() || low) confirm(CopyPrompt(collisions, low))
        verifyVolume()
        require(freeSpace(destination.toFile()) >= size) { app.getString(R.string.files_copy_no_space) }
        bytes = 0L
        current = CopyProgress(toUsb, total = total, size = size)
        progress(current)
    }

    private fun advanced(count: Int) {
        checkActive()
        bytes += count
        if (bytes - current.bytes >= 256 * 1024) {
            current = current.copy(bytes = bytes)
            progress(current)
        }
    }

    private fun completed() {
        current = current.copy(bytes = bytes, completed = current.completed + 1)
        progress(current)
    }

    private val jobs = app.filesDir.toPath().resolve("jobs")

    private val localEntryCache = mutableMapOf<String, Triple<java.nio.file.attribute.FileTime, java.nio.file.attribute.FileTime?, String>>()

    private fun localFiles(): Map<String, List<Path>> {
        if (Files.notExists(jobs)) return emptyMap()
        val seen = mutableSetOf<String>()
        return Files.list(jobs).use { paths ->
            val result = paths.iterator().asSequence().filter { !it.fileName.toString().startsWith('.') && Files.isDirectory(it, NOFOLLOW_LINKS) }
                .groupBy { directory ->
                    checkActive()
                    val id = directory.fileName.toString()
                    seen.add(id)
                    val dirMtime = Files.getLastModifiedTime(directory, NOFOLLOW_LINKS)
                    val nameFile = directory.resolve("name")
                    val nameMtime = if (Files.exists(nameFile, NOFOLLOW_LINKS)) Files.getLastModifiedTime(nameFile, NOFOLLOW_LINKS) else null
                    val cached = localEntryCache[id]
                    if (cached != null && cached.first == dirMtime && cached.second == nameMtime) cached.third
                    else {
                        fun field(name: String) = directory.resolve(name).takeIf { Files.exists(it) }?.let {
                            Files.readAllBytes(it).toString(Charsets.UTF_8)
                        }
                        val name = field("name") ?: JobArtifact.readUnverifiedIdentity(directory, checkActive).fileName
                        val key = listOfNotNull(field("folder"), name).joinToString("/").lowercase()
                        localEntryCache[id] = Triple(dirMtime, nameMtime, key)
                        key
                    }
                }
            localEntryCache.keys.retainAll(seen)
            result
        }
    }

    private fun publish(staged: Path, destination: Path, relative: String, previous: Path?) {
        // The printer admits jobs under this same lock. Never reuse an artifact UUID.
        val retired = jobs.resolve(".import-retired-${destination.fileName}")
        runBlocking {
            app.artifactMutation.withLock {
                checkActive()
                require(localFiles()[relative.lowercase()].orEmpty() == listOfNotNull(previous)) {
                    app.getString(R.string.files_destination_changed)
                }
                if (previous != null) {
                    val record = dev.snapmaker.reloaded.job.JobRunJournal(app.filesDir.toPath().resolve("session")).read()
                    require(record?.artifactId != previous.fileName.toString()) { app.getString(R.string.files_retained) }
                }
                checkActive()
                Files.move(staged, destination, ATOMIC_MOVE)
                if (previous != null) try {
                    Files.move(previous, retired, ATOMIC_MOVE)
                } catch (failure: Exception) {
                    Files.move(destination, staged, ATOMIC_MOVE)
                    throw failure
                }
            }
        }
        // Interrupted cleanup is retried by JobImporter on the next launch.
        if (previous != null) Files.walk(retired).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
        }
    }

    fun toLocal(root: Path, directory: Path, selection: List<SourceEntry>, type: WorkType) {
        val entries = SourceFiles.expand(root, selection, type, checkActive)
        val index = LocalFolders(jobs)
        val folders = index.read()
        val existing = localFiles()
        val byPath = folders.filter { it.type == type }.associateBy { it.path.lowercase() }
        val names = mutableSetOf<String>()
        val added = mutableListOf<LocalFolder>()
        val files = entries.filterNot { it.directory }
        val collisions = mutableListOf<String>()
        for (entry in entries) {
            require(entry.path.startsWith(directory) && entry.path == entry.path.normalize())
            val path = directory.relativize(entry.path)
            val relative = path.toString()
            val key = relative.lowercase()
            val matches = existing[key].orEmpty()
            require(names.add(key) && matches.size <= 1) { app.getString(R.string.files_copy_exists, relative) }
            val folder = byPath[key]
            if (entry.directory) {
                require(matches.isEmpty() && (folder == null || folder.path == relative)) { app.getString(R.string.files_copy_exists, relative) }
                if (folder == null) added.add(LocalFolder(type, relative, entry.modified))
            } else {
                require(folder == null && validFolder(path.parent?.toString().orEmpty()) && SourceFiles.validName(path.fileName.toString())) {
                    app.getString(R.string.files_copy_exists, relative)
                }
                if (matches.isNotEmpty()) collisions.add(relative)
            }
        }
        if (collisions.isNotEmpty()) {
            val retained = dev.snapmaker.reloaded.job.JobRunJournal(app.filesDir.toPath().resolve("session")).read()?.artifactId
            require(collisions.none { existing.getValue(it.lowercase()).single().fileName.toString() == retained }) {
                app.getString(R.string.files_retained)
            }
        }
        begin(false, entries.size, files.sumOf { it.size }, app.filesDir.toPath(), collisions)
        checkActive()
        entries.forEach { checkActive(); SourceFiles.verify(root, it) }
        if (added.isNotEmpty()) index.write(folders + added)
        repeat(entries.size - files.size) { completed() }
        for (file in files) {
            checkActive()
            val relative = directory.relativize(file.path)
            val previous = existing[relative.toString().lowercase()]?.single()
            SourceFiles.verify(root, file)
            app.jobImporter.import(file.path.fileName.toString(), {
                object : FilterInputStream(SourceFiles.open(root, file.path)) {
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                        super.read(buffer, offset, length).also { if (it > 0) advanced(it) }
                }
            }, checkActive, folder = relative.parent?.toString().orEmpty(), publish = { staged, destination ->
                verifyVolume()
                SourceFiles.verify(root, file)
                publish(staged, destination, relative.toString(), previous)
            })
            completed()
        }
    }

    private data class Stamp(val key: Any?, val size: Long, val modified: java.nio.file.attribute.FileTime)

    private fun stamp(path: Path): Stamp? = try {
        val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        require(attrs.isRegularFile) { app.getString(R.string.files_copy_exists, path.fileName) }
        Stamp(attrs.fileKey(), attrs.size(), attrs.lastModifiedTime())
    } catch (_: java.nio.file.NoSuchFileException) { null }

    fun toUsb(root: Path, folder: String, jobs: List<StoredJob>, folders: List<LocalFolder> = emptyList()) {
        require(validFolder(folder))
        val base = root.toRealPath()
        val prefix = if (folder.isEmpty()) "" else "$folder/"
        val names = mutableSetOf<String>()
        fun relative(path: String): Path {
            require(path.startsWith(prefix) && path != prefix)
            val result = Paths.get(path.removePrefix(prefix))
            require(names.add(result.toString().lowercase())) { app.getString(R.string.files_copy_exists, result) }
            return result
        }
        fun directory(path: Path?, create: Boolean): Path {
            var parent = base
            if (path != null) for (segment in path) {
                checkActive()
                parent = parent.resolve(segment)
                if (Files.notExists(parent, NOFOLLOW_LINKS)) {
                    if (create) Files.createDirectory(parent) else return parent
                }
                require(Files.isDirectory(parent, NOFOLLOW_LINKS)) { app.getString(R.string.files_copy_exists, parent.fileName) }
            }
            return parent
        }
        val directories = folders.map { relative(it.path).also { path -> directory(path, false) } }
        val destinations = jobs.map { job ->
            checkActive()
            require(WorkType.fromFileName(job.displayName) == job.identity.workType)
            require(validFolder(job.folder) && SourceFiles.validName(job.displayName))
            val path = relative(if (job.folder.isEmpty()) job.displayName else "${job.folder}/${job.displayName}")
            directory(path.parent, false)
            path to stamp(base.resolve(path))
        }
        begin(true, jobs.size + folders.size, jobs.sumOf { it.identity.originalBytes }, base,
            destinations.filter { it.second != null }.map { it.first.toString() })
        directories.forEach { directory(it, true); completed() }
        val buffer = ByteArray(64 * 1024)
        for ((index, job) in jobs.withIndex()) {
            checkActive()
            val (path, previous) = destinations[index]
            val destination = base.resolve(path)
            val parent = directory(path.parent, true)
            val temporary = Files.createTempFile(parent, ".artisan-", ".part")
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                Files.newInputStream(job.directory.resolve("original.gcode"), NOFOLLOW_LINKS).use { input ->
                    temporary.toFile().outputStream().use { output ->
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            digest.update(buffer, 0, count)
                            advanced(count)
                        }
                        output.fd.sync()
                    }
                }
                check(digest.digest().toHexString() == job.identity.originalSha256) { "Local file changed during copy" }
                checkActive()
                verifyVolume()
                require(directory(path.parent, false) == parent && stamp(destination) == previous) {
                    app.getString(R.string.files_destination_changed)
                }
                checkActive()
                if (previous == null) Files.move(temporary, destination)
                else Files.move(temporary, destination, ATOMIC_MOVE, REPLACE_EXISTING)
                completed()
            } finally { Files.deleteIfExists(temporary) }
        }
    }
}
