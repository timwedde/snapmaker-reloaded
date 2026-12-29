package dev.snapmaker.reloaded.touchscreen.jobs

import dev.snapmaker.reloaded.jobs.JobArtifact
import dev.snapmaker.reloaded.jobs.JobMetadataReader
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.UUID

/** Builds and validates privately before one atomic library publication. Run on I/O. */
class JobImporter(private val root: Path) {
    private var initialized = false
    /** One importer per application library. Remove only imports abandoned by an older process. */
    @Synchronized private fun initialize(checkActive: () -> Unit) {
        if (initialized) return
        Files.createDirectories(root)
        Files.list(root).use { paths -> paths.filter { it.fileName.toString().startsWith(".import-") }.forEach { directory ->
            checkActive()
            Files.walk(directory).use { files -> files.sorted(Comparator.reverseOrder()).forEach { checkActive(); Files.deleteIfExists(it) } }
        } }
        initialized = true
    }
    fun import(fileName: String, open: () -> InputStream, checkActive: () -> Unit = {},
        folder: String = "",
        publish: (Path, Path) -> Unit = { staged, destination -> Files.move(staged, destination, ATOMIC_MOVE) },
        validate: (JobArtifact) -> Unit = {}): StoredJob {
        require(validFolder(folder))
        require(SourceFiles.isGcode(fileName)) { "Select a supported job file" }
        checkActive()
        initialize(checkActive)
        val id = UUID.randomUUID().toString()
        val staged = root.resolve(".import-$id")
        val destination = root.resolve(id)
        try {
            val artifact = JobArtifact.import(open(), staged, fileName, checkCancelled = checkActive)
            validate(artifact)
            val metadata = JobMetadataReader.read(staged.resolve("original.gcode"), checkActive)
            require(metadata.matchesWorkType(artifact.identity.workType)) { "Job header conflicts with the file type" }
            dev.snapmaker.reloaded.jobs.JobMetadataCache.write(staged, metadata)
            if (folder.isNotEmpty()) Files.write(staged.resolve("folder"), folder.toByteArray())
            val stored = StoredJob(id, artifact.identity, metadata, destination, Files.getLastModifiedTime(staged.resolve("original.gcode")).toMillis(), folder = folder)
            checkActive()
            publish(staged, destination)
            return stored
        } catch (failure: Throwable) {
            if (Files.exists(staged)) try {
                Files.walk(staged).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
            } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }
}
