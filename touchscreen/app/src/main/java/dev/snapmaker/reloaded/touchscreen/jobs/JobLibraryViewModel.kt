package dev.snapmaker.reloaded.touchscreen.jobs

import android.app.Application
import android.os.FileObserver
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import dev.snapmaker.reloaded.touchscreen.R
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.snapmaker.reloaded.jobs.WorkType
import dev.snapmaker.reloaded.jobs.JobArtifact
import dev.snapmaker.reloaded.jobs.JobIdentity
import dev.snapmaker.reloaded.jobs.JobMetadata
import dev.snapmaker.reloaded.jobs.JobMetadataCache
import dev.snapmaker.reloaded.jobs.JobMetadataReader
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.nio.file.Files
import java.nio.file.Path

/** Imported jobs stay app-private; mutations share print admission and respect the retained print record. */
@Immutable
data class StoredJob(val id: String, val identity: JobIdentity, val metadata: JobMetadata, val directory: Path, val modified: Long = 0, val displayName: String = identity.fileName, val folder: String = "")
@Immutable
data class PendingFilePrint(val job: StoredJob, val bedMode: dev.snapmaker.reloaded.controller.BedHeatMode)

@Immutable
data class JobLibraryState(val jobs: List<StoredJob> = emptyList(), val busy: Boolean = false, val error: String? = null, val canCancel: Boolean = true, val pendingPrint: PendingFilePrint? = null, val folders: List<LocalFolder> = emptyList())

class JobLibraryViewModel(application: Application) : AndroidViewModel(application) {
    private val mutableState = MutableStateFlow(JobLibraryState())
    val state = mutableState.asStateFlow()
    private val mutableCopy = MutableStateFlow<CopyProgress?>(null)
    internal val copyProgress = mutableCopy.asStateFlow()
    var order by androidx.compose.runtime.mutableStateOf(FileOrder.DATE_DESCENDING)
    private val root get() = getApplication<Application>().filesDir.toPath().resolve("jobs")
    private var operation: Job? = null
    private var observer: FileObserver? = null
    private var reloadPending = false
    private val selfMutatedIds = ConcurrentHashMap<String, Long>()

    private fun markSelfMutated(id: String) {
        val now = System.nanoTime()
        selfMutatedIds[id] = now
        selfMutatedIds.entries.removeIf { now - it.value > 2_000_000_000L }
    }

    private fun isSelfMutated(name: String?): Boolean {
        val id = name?.substringBefore('/') ?: return false
        val at = selfMutatedIds[id] ?: return false
        return System.nanoTime() - at <= 2_000_000_000L
    }

    init { reload() }

    private fun reload() {
        if (state.value.busy) { reloadPending = true; return }
        readLibrary()
    }

    private fun readLibrary() = operation {
        withContext(Dispatchers.IO) { Files.createDirectories(root) }
        if (observer == null) observer = observeDirectory(root) { name ->
            if (name?.startsWith(".") != true && !isSelfMutated(name)) viewModelScope.launch { reload() }
        }
        val owner = currentCoroutineContext()
        val loaded = runInterruptible(Dispatchers.IO) {
            Files.createDirectories(root)
            val jobs = mutableListOf<StoredJob>()
            val failures = mutableListOf<String>()
            Files.list(root).use { paths -> paths.filter { Files.isDirectory(it) && !it.fileName.toString().startsWith(".") }.forEach { directory ->
                owner.ensureActive()
                try {
                    val identity = JobArtifact.readUnverifiedIdentity(directory) { owner.ensureActive() }
                    val modified = Files.getLastModifiedTime(directory.resolve("original.gcode")).toMillis()
                    val metadata = JobMetadataCache.read(directory)
                        ?: JobMetadataReader.read(directory.resolve("original.gcode")) { owner.ensureActive() }.also {
                            runCatching { JobMetadataCache.write(directory, it) }
                        }
                    val folder = directory.resolve("folder").takeIf { Files.exists(it) }?.let { Files.readAllBytes(it).toString(Charsets.UTF_8) }.orEmpty()
                    require(validFolder(folder)) { "Invalid local folder" }
                    jobs.add(StoredJob(directory.fileName.toString(), identity, metadata, directory, modified,
                        directory.resolve("name").takeIf { Files.exists(it) }?.let { Files.readAllBytes(it).toString(Charsets.UTF_8) } ?: identity.fileName, folder))
                } catch (error: Exception) {
                    owner.ensureActive()
                    failures.add("${directory.fileName}: ${error.message}")
                }
            } }
            JobLibraryState(jobs.asReversed(), folders = LocalFolders(root).read(), error = failures.takeIf { it.isNotEmpty() }
                ?.joinToString(prefix = "Some local artifacts could not be verified:\n", separator = "\n"))
        }
        mutableState.value = loaded.copy(busy = true, pendingPrint = state.value.pendingPrint)
    }

    fun import(root: Path, file: Path) = importFile(root, file)

    fun importForPrint(root: Path, file: Path, mode: dev.snapmaker.reloaded.controller.BedHeatMode) = importFile(root, file, mode)

    fun consumePrintRequest() { mutableState.update { it.copy(pendingPrint = null) } }

    private fun importFile(root: Path, file: Path, mode: dev.snapmaker.reloaded.controller.BedHeatMode? = null) = operation {
        val owner = currentCoroutineContext()
        val stored = runInterruptible(Dispatchers.IO) {
            (getApplication<Application>() as dev.snapmaker.reloaded.touchscreen.ArtisanApplication).jobImporter.import(
                file.fileName.toString(),
                { SourceFiles.open(root, file) },
                { owner.ensureActive() },
                publish = { staged, destination ->
                    markSelfMutated(destination.fileName.toString())
                    Files.move(staged, destination, ATOMIC_MOVE)
                },
            )
        }
        mutableState.update { it.copy(jobs = listOf(stored) + it.jobs, pendingPrint = mode?.let { mode -> PendingFilePrint(stored, mode) }) }
    }

    fun copyToLocal(root: Path, directory: Path, entries: List<SourceEntry>, type: WorkType) = copy(false, root) {
        toLocal(root, directory, entries, type)
    }

    fun copyToUsb(root: Path, folder: String, jobs: List<StoredJob>, folders: List<LocalFolder>) = copy(true, root) {
        require(state.value.jobs.containsAll(jobs)) { "Unknown local file" }
        require(state.value.folders.containsAll(folders))
        toUsb(root, folder, jobs, folders)
    }

    internal fun confirmCopy(prompt: CopyPrompt) {
        if (mutableCopy.value?.prompt === prompt) prompt.approved.complete(Unit)
    }

    fun dismissCopy() { if (mutableCopy.value?.done == true) mutableCopy.value = null }

    private fun copy(toUsb: Boolean, volume: Path, transfer: FileTransfer.() -> Unit) = operation {
        val app = getApplication<Application>() as dev.snapmaker.reloaded.touchscreen.ArtisanApplication
        val owner = currentCoroutineContext()
        mutableCopy.value = CopyProgress(toUsb)
        try {
            runInterruptible(Dispatchers.IO) {
                fun checkVolume() {
                    owner.ensureActive()
                    check(StorageSources.discover(app).any { it.root == volume }) { app.getString(R.string.storage_browser_no_drives) }
                }
                checkVolume()
                val mounted = volume.toRealPath()
                val volumeKey = Files.readAttributes(mounted, java.nio.file.attribute.BasicFileAttributes::class.java).fileKey()
                fun verifyVolume() {
                    checkVolume()
                    check(volume.toRealPath() == mounted &&
                        Files.readAttributes(mounted, java.nio.file.attribute.BasicFileAttributes::class.java).fileKey() == volumeKey) {
                        app.getString(R.string.storage_browser_no_drives)
                    }
                }
                FileTransfer(app, { owner.ensureActive() }, { mutableCopy.value = it }, confirm = { prompt ->
                    mutableCopy.update { it?.copy(prompt = prompt) }
                    runBlocking {
                        while (withTimeoutOrNull(500) { prompt.approved.await() } == null) verifyVolume()
                    }
                    verifyVolume()
                }, verifyVolume = ::verifyVolume).transfer()
            }
            mutableCopy.update { it?.copy(done = true) }
        } catch (cancelled: CancellationException) {
            mutableCopy.value = null
            throw cancelled
        } catch (failure: Exception) {
            val message = when {
                failure is java.io.IOException && failure.message?.contains("ENOSPC") == true -> app.getString(R.string.files_copy_no_space)
                failure is java.nio.file.NoSuchFileException -> app.getString(R.string.files_destination_changed)
                else -> failure.message ?: failure.javaClass.simpleName
            }
            mutableCopy.update { it?.copy(done = true, prompt = null, error = message) }
        } finally {
            if (!toUsb) reloadPending = true
        }
    }

    fun rename(job: StoredJob, name: String) = operation(cancelable = false) {
        require(SourceFiles.validName(name) && WorkType.fromFileName(name) == job.identity.workType) { "Invalid G-code filename" }
        require(state.value.jobs.any { it.id == job.id }) { "Unknown imported file" }
        val relative = if (job.folder.isEmpty()) name else "${job.folder}/$name"
        require(state.value.jobs.none { it.id != job.id && it.folder == job.folder && it.displayName.equals(name, true) } &&
            state.value.folders.none { it.type == job.identity.workType && it.path.equals(relative, true) }) {
            getApplication<Application>().getString(R.string.files_copy_exists, relative)
        }
        val directory = root.resolve(job.id).normalize()
        require(directory.parent == root) { "Invalid imported file path" }
        withContext(Dispatchers.IO + NonCancellable) { mutateImported(setOf(job.id)) {
            val staged = directory.resolve(".name")
            Files.write(staged, name.toByteArray(Charsets.UTF_8))
            Files.move(staged, directory.resolve("name"), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } }
        mutableState.update { it.copy(jobs = it.jobs.map { entry -> if (entry.id == job.id) entry.copy(displayName = name) else entry }) }
    }

    fun remove(job: StoredJob) = removeAll(listOf(job))

    fun removeAll(jobs: List<StoredJob>) = removeSelection(jobs, emptyList())

    internal fun removeSelection(jobs: List<StoredJob>, folders: List<LocalFolder>) = operation(cancelable = false) {
        val ids = jobs.map { it.id }.toSet()
        require(state.value.jobs.containsAll(jobs) && state.value.folders.containsAll(folders)) { "Unknown imported file" }
        val directories = ids.map { root.resolve(it).normalize().also { directory ->
            require(directory.parent == root) { "Invalid imported file path" }
        } }
        try { withContext(Dispatchers.IO + NonCancellable) { mutateImported(ids) {
            ids.forEach(::markSelfMutated)
            directories.forEach(::deleteDirectory)
            if (folders.isNotEmpty()) {
                markSelfMutated("folders.txt")
                val index = LocalFolders(root)
                index.write(index.read() - folders.toSet())
                mutableState.update { it.copy(folders = it.folders - folders.toSet()) }
            }
        } } }
        finally {
            val remaining = withContext(Dispatchers.IO) { state.value.jobs.filter { Files.exists(it.directory) } }
            mutableState.update { it.copy(jobs = remaining) }
        }
    }

    fun cancel() { if (state.value.canCancel) operation?.cancel() }

    private fun operation(cancelable: Boolean = true, block: suspend () -> Unit) {
        if (state.value.busy) return
        mutableState.update { it.copy(busy = true, error = null, canCancel = cancelable) }
        operation = viewModelScope.launch {
            try { block() }
            catch (failure: CancellationException) { throw failure }
            catch (failure: Exception) { mutableState.update { it.copy(error = failure.message ?: "File operation failed") } }
            finally {
                mutableState.update { it.copy(busy = false) }
                if (reloadPending && viewModelScope.isActive) { reloadPending = false; reload() }
            }
        }
    }

    override fun onCleared() {
        observer?.stopWatching()
    }

    private suspend fun mutateImported(ids: Set<String>, action: () -> Unit) {
        val app = getApplication<Application>() as dev.snapmaker.reloaded.touchscreen.ArtisanApplication
        app.artifactMutation.withLock {
            val record = dev.snapmaker.reloaded.job.JobRunJournal(app.filesDir.toPath().resolve("session")).read()
            require(record?.artifactId !in ids) { app.getString(R.string.files_retained) }
            action()
        }
    }

    private fun deleteDirectory(directory: Path) {
        Files.walk(directory).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
    }
}
