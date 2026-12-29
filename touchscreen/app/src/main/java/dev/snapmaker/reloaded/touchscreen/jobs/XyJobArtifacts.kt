package dev.snapmaker.reloaded.touchscreen.jobs

import android.content.Context
import dev.snapmaker.reloaded.job.*
import dev.snapmaker.reloaded.jobs.JobArtifact
import dev.snapmaker.reloaded.jobs.JobIdentity
import dev.snapmaker.reloaded.jobs.XyCalibrationFiles
import kotlinx.coroutines.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/** Shared by standalone XY and first-use setup, under their exclusive controller lease. */
internal class XyJobArtifacts(context: Context, private val ioDispatcher: CoroutineDispatcher) {
    private val root = context.filesDir.toPath().resolve("jobs")
    private val journal = JobRunJournal(context.filesDir.toPath().resolve("session"))
    private val recovery = RecoveryIntentStore(context.filesDir.toPath().resolve("session"))
    private val owned = mutableSetOf<Path>()
    private var current: JobArtifact? = null
    private var opened = false

    suspend fun open() = withContext(ioDispatcher) {
        check(recovery.read() == null) { "Resolve the previous recovery action before calibration" }
        Files.createDirectories(root)
        prune(journal.read()?.artifactId)
        opened = true
    }

    suspend fun prepareCalibration(left: Double, right: Double): JobArtifact = prepare { directory, checkActive ->
        XyCalibrationFiles.prepareCalibration(left, right, directory, checkActive)
    }
    suspend fun prepareVerification(left: Double, right: Double, targets: XyHeatingTargets): JobArtifact = prepare { directory, checkActive ->
        XyCalibrationFiles.prepareVerification(left, right, targets.left, targets.right, targets.bed, directory, checkActive)
    }
    private suspend fun prepare(create: (Path, () -> Unit) -> JobArtifact): JobArtifact = withContext(ioDispatcher) {
        check(opened)
        val task = currentCoroutineContext()
        val directory = root.resolve(".xy-${UUID.randomUUID()}").also(owned::add)
        create(directory) { task.ensureActive() }.also { current = it }
    }

    suspend fun beforeAction(action: JobAction, identity: JobIdentity) {
        val artifact = checkNotNull(current)
        check(artifact.identity == identity) { "XY job artifact changed" }
        withContext(NonCancellable + ioDispatcher) {
            journal.write(JobRunRecord(artifact.directory.fileName.toString(), identity, JobPhase.UNKNOWN, action))
        }
    }

    /** Call only after joining the job reader. Uncertain jobs retain the exact served file. */
    suspend fun close(lastJob: JobState?) {
        try {
            if (opened) withContext(ioDispatcher) {
                val record = journal.read()
                if (record != null && owned.any { it.fileName.toString() == record.artifactId } &&
                    lastJob?.identity == record.identity && lastJob.phase in setOf(JobPhase.COMPLETED, JobPhase.STOPPED)) journal.clear()
                prune(journal.read()?.artifactId)
            }
        } finally { owned.clear(); current = null; opened = false }
    }

    private fun prune(keep: String?) {
        Files.list(root).use { paths -> paths.filter {
            it.fileName.toString().startsWith(".xy-") && it.fileName.toString() != keep
        }.forEach { directory ->
            Files.walk(directory).use { children -> children.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        } }
    }
}
