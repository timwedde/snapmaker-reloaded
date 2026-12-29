package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.runtime.Immutable
import dev.snapmaker.reloaded.job.*
import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.controller.FixedPoint
import dev.snapmaker.reloaded.controller.BedHeatMode
import dev.snapmaker.reloaded.controller.Extruder
import dev.snapmaker.reloaded.controller.FdmFan
import dev.snapmaker.reloaded.controller.PurifierGear
import dev.snapmaker.reloaded.jobs.ExecutableLines
import dev.snapmaker.reloaded.jobs.JobArtifact
import dev.snapmaker.reloaded.jobs.JobIdentity
import dev.snapmaker.reloaded.jobs.WorkType
import dev.snapmaker.reloaded.jobs.JobMetadata
import dev.snapmaker.reloaded.jobs.JobMetadataCache
import dev.snapmaker.reloaded.jobs.JobMetadataReader
import dev.snapmaker.reloaded.control.ControllerLease
import dev.snapmaker.reloaded.protocol.SacpFrame
import dev.snapmaker.reloaded.protocol.ControllerMode
import dev.snapmaker.reloaded.protocol.ReadOnlyCommands
import dev.snapmaker.reloaded.protocol.FdmStatus
import dev.snapmaker.reloaded.protocol.BedStatus
import dev.snapmaker.reloaded.protocol.ModuleInfo
import dev.snapmaker.reloaded.protocol.ReadOnlyRequest
import dev.snapmaker.reloaded.protocol.EnclosureStatus
import dev.snapmaker.reloaded.protocol.PurifierStatus
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.file.Path

private val FDM_HEAD_IDS = setOf(0, 13)
private val ALL_HEAD_IDS = setOf(0, 1, 2, 13, 14, 15, 19, 20, 23)
private val ACCESSORY_DEVICE_IDS = setOf(5, 16, 7)
private val ENCLOSURE_DEVICE_IDS = setOf(5, 16)
private val RESTORABLE_PHASES = setOf(JobPhase.READY, JobPhase.COMPLETED, JobPhase.STOPPED)
private val PREPARABLE_PHASES = setOf(JobPhase.EMPTY, JobPhase.READY, JobPhase.COMPLETED, JobPhase.STOPPED)
private val TERMINAL_PHASES = setOf(JobPhase.COMPLETED, JobPhase.STOPPED)
private val ACTIVE_PHASES = setOf(JobPhase.WORKING, JobPhase.PAUSED)
private val REMOTE_ACTION_COMMANDS = setOf(4, 5, 6)
private const val MAX_ACCESSORY_POLL_ATTEMPTS = 15

class PrintAdmissionBusy : IllegalStateException("Another print action or workflow is active")

data class ActivePrintFile(val fileName: String, val totalLines: Long, val estimatedSeconds: Long)

@Immutable
data class PrintAccessories(val present: Boolean = false, val enclosure: EnclosureStatus? = null,
    val purifier: PurifierStatus? = null, val error: String? = null)

/** Snapshot of descriptive file declarations and controller readback. */
@Immutable
data class PrintStartReview(val metadata: JobMetadata, val head: ModuleInfo, val fdm: FdmStatus,
    val bed: BedStatus) {
    val toolheadMismatch get() = metadata.declaredToolheadId?.let { it != head.deviceId } ?: false
    val nozzleMismatches: List<Int> get() = if (head.deviceId != 13) emptyList() else
        listOf(metadata.nozzle0DiameterMm, metadata.nozzle1DiameterMm).mapIndexedNotNull { index, declared ->
            val actual = fdm.extruders.singleOrNull { it.index == index }?.nozzleDiameter
            index.takeIf { declared != null && actual != null && declared != actual }
        }
    val longRetraction get() = head.deviceId == 13 &&
        listOfNotNull(metadata.extruder0RetractionMm, metadata.extruder1RetractionMm).any { it > 2.0 }
}

/** Service-owned job lifecycle. Transport creation is explicit; process restoration never reconnects. */
class PrintOwner(
    private val scope: CoroutineScope,
    private val journal: JobRunJournal,
    private val recoveryIntent: RecoveryIntentStore,
    private val controllerFactory: () -> ControllerLease,
    private val artifactRoot: Path,
    nowMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    private val foreground: (Boolean) -> Unit,
    private val completionCue: () -> Unit = {},
    private val artifactMutation: Mutex = Mutex(),
    private val guardMachining: (MachiningReview) -> Unit = {},
) {
    private val clock = ObservedJobClock(nowMillis)
    private val mutableObservedSeconds = MutableStateFlow<Long?>(null)
    val observedSeconds = mutableObservedSeconds.asStateFlow()
    private val mutableTimeline = MutableStateFlow<JobTimeline?>(null)
    internal val timeline = mutableTimeline.asStateFlow()
    private val mutableState = MutableStateFlow(JobState())
    val state = mutableState.asStateFlow()
    private val mutableBusy = MutableStateFlow(true)
    val busy = mutableBusy.asStateFlow()
    private val mutableError = MutableStateFlow<String?>(null)
    val error = mutableError.asStateFlow()
    private val mutableHasRecord = MutableStateFlow(false)
    val hasRecord = mutableHasRecord.asStateFlow()
    private val mutableRecoveryAvailable = MutableStateFlow(false)
    val recoveryAvailable = mutableRecoveryAvailable.asStateFlow()
    private val mutableDeclineRecoveryAvailable = MutableStateFlow(false)
    val declineAvailable = mutableDeclineRecoveryAvailable.asStateFlow()
    private val mutableRecoveryMode = MutableStateFlow(false)
    val recoveryMode = mutableRecoveryMode.asStateFlow()
    private val telemetryState = PrintTelemetryState()
    // Only the layout survives transient telemetry loss. Never reuse readings for an adjustment.
    private val mutableNozzleSlots = MutableStateFlow(1)
    val nozzleSlots = mutableNozzleSlots.asStateFlow()
    val tuning = telemetryState.values
    val unavailableTelemetry = telemetryState.unavailable
    private val mutableFilamentRefill = MutableStateFlow<FilamentRefillGuidance?>(null)
    /** Ephemeral sensor guidance and software completion, never proof of physical passage. */
    val filamentRefill = mutableFilamentRefill.asStateFlow()
    private val mutableAccessories = MutableStateFlow(PrintAccessories())
    val accessories = mutableAccessories.asStateFlow()
    private val mutableMachiningReview = MutableStateFlow<MachiningReview?>(null)
    val machiningReview = mutableMachiningReview.asStateFlow()
    private val mutableMachiningTelemetry = MutableStateFlow<MachiningTelemetry?>(null)
    val machiningTelemetry = mutableMachiningTelemetry.asStateFlow()
    private val mutableStartReview = MutableStateFlow<PrintStartReview?>(null)
    val startReview = mutableStartReview.asStateFlow()
    private val mutableStartBedMode = MutableStateFlow(BedHeatMode.GLOBAL)
    val startBedMode = mutableStartBedMode.asStateFlow()
    private val mutableActiveFile = MutableStateFlow<ActivePrintFile?>(null)
    val activeFile = mutableActiveFile.asStateFlow()
    val controllerSession: ControllerSession? get() = session?.controllerSession?.takeIf { it.connected }
    private val metadata get() = timeline.value?.metadata
    private var accessoryRefresh: Job? = null
    private var artifactId: String? = null
    @Volatile private var session: JobSession? = null
    private var recoveryInfo: RecoveryInfo? = null
    private var collectors: Job? = null
    private enum class ActionPolicy { DURABLE, DECLINE, SETTINGS, STOP }
    private val actionLock = Any()
    private val actions = mutableMapOf<Job, ActionPolicy>()
    private val durablePolicies = setOf(ActionPolicy.DURABLE, ActionPolicy.DECLINE)
    private val mutableStopAvailable = MutableStateFlow(false)
    /** Stop can overlap settings/readback, but must not overtake durable transitions. */
    val stopAvailable = mutableStopAvailable.asStateFlow()
    private var recordingTerminal = false
    private val terminalSettled = MutableStateFlow(true)
    private var recordedTerminal: Pair<JobIdentity?, JobPhase>? = null
    private var initializing = true
    private val initialization: Job
    private var actionVersion = 0
    private var stopping = false
    private var closing = false
    @Volatile private var normalStartPending = false

    init {
        initialization = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val previous = runInterruptible(Dispatchers.IO) { journal.read() }
                val attempt = runInterruptible(Dispatchers.IO) { recoveryIntent.read() }
                if (previous != null) {
                    artifactId = previous.artifactId
                    mutableHasRecord.value = true
                    mutableState.value = previous.restoredState()
                    val observedMillis = previous.observedMillis
                    if (attempt == null && observedMillis != null && previous.phase in RESTORABLE_PHASES) {
                        clock.restore(observedMillis)
                        mutableObservedSeconds.value = observedMillis / 1000
                    }
                }
                if (attempt != null) {
                    mutableHasRecord.value = true
                    mutableRecoveryMode.value = true
                    mutableError.value = uncertainRecoveryMessage(attempt.action)
                }
            } catch (failure: Exception) {
                ensureActive()
                mutableHasRecord.value = true
                mutableError.value = mutableError.value ?: "Cannot verify previous session: ${failure.message}"
            }
        }
        initialization.invokeOnCompletion {
            synchronized(actionLock) { initializing = false; updateActionGates() }
        }
        initialization.start()
    }

    /** Explicit retained connection for status/remote routing before a file is selected. */
    suspend fun connectAndAwait(): ControllerSession = retainedAction {
        session?.let {
            check(it.state.value.connected) { "Close the disconnected session before reconnecting" }
            return@retainedAction it.controllerSession
        }
        check(!hasRecord.value) { "Resolve the previous print record before connecting" }
        runInterruptible(Dispatchers.IO) { recoveryIntent.read() }
        foreground(true)
        val job = createSession()
        try {
            job.connect()
            job.requireIdleController()
            session = job
            mutableState.value = job.state.value
            collectors = scope.launch {
                job.state.collect { current ->
                    if (session === job) {
                        mutableState.value = current
                        if (!current.connected) { job.close(); foreground(false) }
                    }
                }
            }
            job.controllerSession
        } catch (failure: Throwable) {
            withContext(NonCancellable) { try { job.close() } finally { foreground(false) } }
            throw failure
        }
    }

    fun prepare(directory: Path, bedMode: BedHeatMode = BedHeatMode.GLOBAL, expected: JobIdentity? = null) = action {
        prepareJob(directory, expected)
        mutableStartBedMode.value = bedMode
    }

    private suspend fun prepareJob(directory: Path, expected: JobIdentity? = null) = artifactMutation.withLock {
        val current = session
        check(!recoveryMode.value && (current == null && !hasRecord.value || current != null &&
            current.state.value.connected && current.state.value.phase in PREPARABLE_PHASES)) {
            "Resolve the current job before selecting another file"
        }
        check(directory.normalize().parent == artifactRoot.normalize()) { "Artifact must belong to the local library" }
        val owner = currentCoroutineContext()
        val artifact = runInterruptible(Dispatchers.IO) {
            recoveryIntent.read() // Corrupt intent must fail closed.
            JobArtifact.open(directory) { owner.ensureActive() }
        }
        check(expected == null || artifact.identity == expected) { "Selected file changed before preparation" }
        val timeline = readTimeline(artifact)
        if (current != null) {
            current.requireIdleController()
            check(current.recoveryInfo().result == 208) { "Resolve controller recovery before preparing another print" }
            // Let read-only polling settle; cancelling a dispatched query would abort the shared link.
            accessoryRefresh?.join()
        } else foreground(true)
        try {
            collectors?.cancelAndJoin()
            collectors = null
            artifactId = directory.fileName.toString()
            synchronized(actionLock) { recordedTerminal = null }
            if (current == null) openSession(artifact, timeline)
            else {
                current.selectForPrint(artifact)
                observeSession(current, artifact, timeline, 0)
            }
            runInterruptible(Dispatchers.IO) { journal.write(JobRunRecord(checkNotNull(artifactId), artifact.identity, JobPhase.READY, null, 0)) }
            mutableHasRecord.value = true
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                try { session?.close(); collectors?.cancelAndJoin() }
                finally { session = null; foreground(false) }
            }
            throw failure
        }
    }

    /** Explicit connection and native identity query. No checkpoint position is inferred. */
    fun inspectRecovery() = action {
        check(!state.value.connected) { "Close the current connection before checking recovery" }
        collectors?.cancelAndJoin()
        session?.close()
        foreground(true)
        val job = createSession()
        session = job
        mutableHasRecord.value = true
        mutableRecoveryMode.value = true
        mutableRecoveryAvailable.value = false
        mutableDeclineRecoveryAvailable.value = false
        recoveryInfo = null
        try {
            job.connect()
            collectors = scope.launch {
                job.state.collect { current ->
                    if (session === job) {
                        mutableState.value = current
                        if (!current.connected) {
                            mutableRecoveryAvailable.value = false
                            mutableDeclineRecoveryAvailable.value = false
                            job.close()
                            foreground(false)
                        }
                    }
                }
            }
            mutableState.value = job.state.value
            job.requireIdleController()
            val info = job.recoveryInfo()
            check(info.result == 0) { "Controller recovery record unavailable (${info.result})" }
            recoveryInfo = info
            val attempt = runInterruptible(Dispatchers.IO) { recoveryIntent.read() }
            check(attempt == null) { uncertainRecoveryMessage(checkNotNull(attempt).action) }
            mutableDeclineRecoveryAvailable.value = true
            val previous = runInterruptible(Dispatchers.IO) { journal.read() }
            check(previous != null && previous.identity.originalMd5 == info.md5 &&
                previous.identity.fileName == info.fileName) { "Controller recovery has no matching app record" }
            val owner = currentCoroutineContext()
            val artifact = runInterruptible(Dispatchers.IO) {
                JobArtifact.open(artifactRoot.resolve(previous.artifactId)) { owner.ensureActive() }.also {
                    check(it.identity == previous.identity) { "Recovery artifact does not match the saved app identity" }
                }
            }
            if (artifact.identity.workType != WorkType.FDM) {
                check(previous.phase == JobPhase.UNKNOWN && previous.action in setOf(JobAction.START, JobAction.PAUSE,
                    JobAction.RESUME, JobAction.RECOVER)) { "No interrupted machining run matches this file" }
            }
            artifactId = previous.artifactId
            job.selectRecoveryArtifact(artifact)
            collectors?.cancelAndJoin()
            observeSession(job, artifact, readTimeline(artifact), previous.observedMillis ?: 0)
            mutableRecoveryAvailable.value = true
        } catch (failure: Throwable) {
            mutableState.value = job.state.value
            if (!job.state.value.connected) withContext(NonCancellable) { job.close(); foreground(false) }
            throw failure
        }
    }

    fun recover() = action {
        check(mutableRecoveryAvailable.value && state.value.connected)
        val job = requireNotNull(session)
        check(job.state.value.identity?.workType == WorkType.FDM) { "Review machining recovery first" }
        job.recover()
        handleRecoveryRefusal(job)
    }

    private suspend fun handleRecoveryRefusal(job: JobSession) {
        if (job.state.value.recoveryRefused) {
            // The request was refused before acceptance. Keep the checkpoint and journal.
            withContext(NonCancellable + Dispatchers.IO) { recoveryIntent.clear() }
            val current = job.state.value
            if (current.connected && current.phase == JobPhase.READY && !current.emergencyStopReported) {
                mutableRecoveryAvailable.value = true
                mutableDeclineRecoveryAvailable.value = true
            }
        }
    }

    /** Dismiss on the retained connection, independent of local artifact availability. */
    fun declineRecovery() = action(ActionPolicy.DECLINE) {
        check(mutableDeclineRecoveryAvailable.value && state.value.connected)
        val job = requireNotNull(session)
        val info = checkNotNull(recoveryInfo)
        withContext(NonCancellable + Dispatchers.IO) { recoveryIntent.beginAttempt(info, RecoveryAction.DECLINE) }
        mutableRecoveryAvailable.value = false
        mutableDeclineRecoveryAvailable.value = false
        mutableObservedSeconds.value = null
        try {
            check(job.clearRecovery() == 0) { "Controller rejected recovery decline" }
            collectors?.cancelAndJoin()
            job.close()
            runInterruptible(Dispatchers.IO) { journal.clear() }
            resetWorkspace()
        } catch (failure: Exception) {
            throw IllegalStateException("${uncertainRecoveryMessage(RecoveryAction.DECLINE)} ${failure.message}", failure)
        } finally {
            withContext(NonCancellable) {
                try {
                    job.close()
                    collectors?.cancelAndJoin()
                    if (session === job) mutableState.value = job.state.value
                } finally { foreground(false) }
            }
        }
    }

    private fun uncertainRecoveryMessage(attempt: RecoveryAction): String =
        "Recovery ${attempt.name.lowercase()} was previously attempted; its outcome is unknown. It will not be repeated."

    private fun createSession(): JobSession {
        normalStartPending = false
        return JobSession.create(controllerFactory(), beforeAction = { action, identity ->
            if (action == JobAction.RECOVER) {
                mutableRecoveryAvailable.value = false
                mutableDeclineRecoveryAvailable.value = false
            }
            if (action == JobAction.START) normalStartPending = true
            withContext(NonCancellable + Dispatchers.IO) {
                if (action == JobAction.RECOVER) recoveryIntent.beginAttempt(checkNotNull(recoveryInfo), RecoveryAction.RECOVER)
                journal.write(JobRunRecord(checkNotNull(artifactId), identity, JobPhase.UNKNOWN, action, clock.elapsedMillis()))
            }
        })
    }

    private suspend fun openSession(artifact: JobArtifact, timeline: JobTimeline): JobSession {
        val job = createSession()
        try {
            job.select(artifact)
            job.connect()
            job.requireIdleController()
            check(job.recoveryInfo().result == 208) {
                "Controller recovery must be checked and explicitly resolved before preparing another print"
            }
            session = job
            observeSession(job, artifact, timeline, 0)
            return job
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                job.close()
                collectors?.cancelAndJoin()
                if (session === job) session = null
            }
            throw failure
        }
    }

    private suspend fun readTimeline(artifact: JobArtifact): JobTimeline {
        val owner = currentCoroutineContext()
        return runInterruptible(Dispatchers.IO) {
            val path = artifact.directory.resolve("original.gcode")
            val metadata = JobMetadataCache.read(artifact.directory)
                ?: JobMetadataReader.read(path) { owner.ensureActive() }.also {
                    runCatching { JobMetadataCache.write(artifact.directory, it) }
                }
            check(metadata.matchesWorkType(artifact.identity.workType)) { "File header conflicts with job type" }
            val commands = if (artifact.identity.workType == WorkType.FDM)
                ExecutableLines.read(path) { owner.ensureActive() } else null
            JobTimeline(artifact.identity, metadata, commands)
        }
    }

    private suspend fun observeSession(job: JobSession, artifact: JobArtifact, timeline: JobTimeline, observedMillis: Long) {
        mutableFilamentRefill.value = null
        mutableMachiningReview.value = null
        mutableMachiningTelemetry.value = null
        mutableStartReview.value = null
        mutableStartBedMode.value = BedHeatMode.GLOBAL
        val id = checkNotNull(artifactId)
        mutableNozzleSlots.value = 1
        job.controllerSession.subscribeJobProgress()
        mutableTimeline.value = timeline
        // Luban, batch requests and recovery use the unmodified physical cursor.
        mutableActiveFile.value = ActivePrintFile(artifact.identity.fileName, artifact.identity.physicalLineCount,
            timeline.metadata.estimatedSeconds ?: 0)
        clock.restore(observedMillis)
        mutableObservedSeconds.value = clock.elapsedMillis() / 1000
        collectors = scope.launch {
            if (artifact.identity.workType != WorkType.FDM) launch { monitorMachining(job) }
            launch {
                combine(filamentRefill, busy) { guide, busy ->
                    guide?.takeIf { !busy && it.step == FilamentRefillStep.READY && it.canLoad }
                }.collect { if (it != null) loadFilament(automatic = true) }
            }
            launch {
                job.fdmReports.collect { packet ->
                    val reports = packet?.records.orEmpty()
                    if (packet != null) updateTelemetry(job) { telemetryState.nozzles(reports) }
                    if (session === job) mutableFilamentRefill.update { guide ->
                        if (guide == null || !job.state.value.canRefill) null
                        else reports.singleOrNull { it.key == guide.moduleKey }?.let { report ->
                            advanceFilamentGuidance(guide, report.extruders)
                        }
                    }
                }
            }
            launch { job.bedReports.collect { packet ->
                if (packet != null) updateTelemetry(job) { telemetryState.bed(packet.records) }
            } }
            launch { job.fanReports.collect { packet ->
                if (packet != null) updateTelemetry(job) { telemetryState.fans(packet.records) }
            } }
            launch {
                var lastPhase: JobPhase? = null
                val cue = PrintCompletionCue()
                var ticker: Job? = null
                job.state.collect { current ->
                    if (cue.observe(current.phase)) completionCue()
                    clock.update(if (current.connected) current.phase else JobPhase.UNKNOWN)
                    mutableObservedSeconds.value = clock.elapsedMillis() / 1000
                    if (clock.running && ticker?.isActive != true) ticker = launch {
                        while (isActive) {
                            delay(1000) // Stock display clock cadence; elapsed time comes from the monotonic source.
                            mutableObservedSeconds.value = clock.elapsedMillis() / 1000
                        }
                    }
                    if (!clock.running) { ticker?.cancel(); ticker = null }
                    // Reserve the terminal write before publishing its state to action callers.
                    val terminalWriters = if (current.phase != lastPhase && current.phase in TERMINAL_PHASES) synchronized(actionLock) {
                        lastPhase = current.phase
                        recordingTerminal = true
                        terminalSettled.value = false
                        ++actionVersion
                        updateActionGates()
                        actions.keys.toList() + listOfNotNull(accessoryRefresh)
                    } else null
                    mutableState.value = current
                    if (current.connected && current.phase == JobPhase.WORKING && normalStartPending) {
                        try {
                            runInterruptible(Dispatchers.IO) { recoveryIntent.clear() }
                            normalStartPending = false
                        } catch (failure: Exception) {
                            ensureActive()
                            mutableError.value = "Cannot record the confirmed new print: ${failure.message}"
                            normalStartPending = false
                        }
                    }
                    if (!current.connected || current.phase != JobPhase.READY) mutableStartReview.value = null
                    if (!current.connected || current.emergencyStopReported || mutableMachiningReview.value?.phase != current.phase)
                        mutableMachiningReview.value = null
                    if (!current.connected || current.emergencyStopReported || mutableMachiningTelemetry.value?.phase != current.phase)
                        mutableMachiningTelemetry.value = null
                    if (!current.canRefill) mutableFilamentRefill.value = null
                    if (!current.connected || current.phase !in ACTIVE_PHASES) {
                        telemetryState.snapshot = null
                        mutableAccessories.value = PrintAccessories()
                    }
                    // Transient snapshots must never overwrite a newer durable action intent.
                    if (terminalWriters != null) {
                        try {
                            // Settle writers and dispatched queries without cancelling the shared reader.
                            terminalWriters.joinAll()
                            runInterruptible(Dispatchers.IO) {
                                recoveryIntent.clear()
                                journal.write(JobRunRecord(id, artifact.identity, current.phase, null, clock.elapsedMillis()))
                            }
                            synchronized(actionLock) { recordedTerminal = current.identity to current.phase }
                            mutableRecoveryAvailable.value = false
                            mutableDeclineRecoveryAvailable.value = false
                            mutableRecoveryMode.value = false
                            recoveryInfo = null
                        } catch (failure: Exception) {
                            ensureActive(); mutableError.value = "Cannot record session state: ${failure.message}"
                            job.abort()
                        } finally {
                            synchronized(actionLock) {
                                recordingTerminal = false
                                terminalSettled.value = true
                                updateActionGates()
                            }
                        }
                    }
                    if (current.phase == JobPhase.UNKNOWN) {
                        try { job.close() }
                        catch (failure: Exception) {
                            ensureActive(); mutableError.value = failure.message ?: "Cannot close print session"
                        } finally { foreground(false) }
                    }
                }
            }
        }
    }

    /** Repeat only a verified terminal file on this owner's live session; never replay a restored record. */
    fun printAgain() = action {
        val job = checkNotNull(session) { "Reconnect and select the file before printing again" }
        val current = job.state.value
        check(current.connected && current.phase in TERMINAL_PHASES &&
            !current.emergencyStopReported && !recoveryMode.value) { "Resolve the current job before printing again" }
        val identity = checkNotNull(current.identity)
        prepareJob(artifactRoot.resolve(checkNotNull(artifactId)), identity)
        if (identity.workType == WorkType.FDM) reviewPreparedStart() else reviewPreparedMachining()
    }

    fun reviewMachining() = action(ActionPolicy.SETTINGS) { reviewPreparedMachining() }

    private suspend fun reviewPreparedMachining() {
        mutableMachiningReview.value = null
        val job = checkNotNull(session)
        val recovering = recoveryMode.value && job.state.value.phase == JobPhase.READY
        check(!recovering || recoveryAvailable.value)
        val review = job.reviewMachining()
        check((review.checkpoint != null) == recovering)
        guardMachining(review)
        synchronized(actionLock) {
            check(!closing && session === job && job.state.value.connected && job.state.value.phase == review.phase)
            mutableMachiningReview.value = review
        }
    }

    internal fun positionMachining(review: MachiningReview, operation: SetupOperation) = action(ActionPolicy.SETTINGS) {
        val job = checkNotNull(session)
        fun guard() {
            check(session === job && !recoveryMode.value && mutableMachiningReview.value === review &&
                job.state.value.let { it.connected && it.phase == JobPhase.READY && !it.emergencyStopReported })
            guardMachining(review)
            review.guardPosition(job.controllerSession)
        }
        check(mutableMachiningReview.value === review && review.phase == JobPhase.READY)
        try {
            val position = review.position(job.controllerSession, operation, ::guard)
            val fresh = job.reviewMachining()
            check(fresh.head == review.head && fresh.enclosure == review.enclosure && fresh.rotary == review.rotary &&
                fresh.coordinates == position) { "Machine changed after positioning. Review again" }
            guard()
            check(mutableMachiningReview.compareAndSet(review, fresh))
        } catch (failure: Throwable) {
            mutableMachiningReview.compareAndSet(review, null)
            throw failure
        }
    }

    /** Release the action slot while the operator checks the setup. The session binds confirmation
     * to this exact review and repeats inventory, position and safety checks at dispatch. */
    internal suspend fun remoteMachining(artifact: JobArtifact?, guard: () -> Unit,
        approve: suspend (MachiningReview) -> Boolean): Int {
        val review = retainedAction {
            guard()
            val job = checkNotNull(session)
            val state = job.state.value
            if (recoveryMode.value || mutableMachiningReview.value != null || state.emergencyStopReported ||
                !state.connected) throw PrintAdmissionBusy()
            if (artifact != null) {
                if (state.phase !in PREPARABLE_PHASES || state.phase == JobPhase.READY && state.identity != artifact.identity)
                    throw PrintAdmissionBusy()
                prepareJob(artifact.directory, artifact.identity)
            } else if (state.phase != JobPhase.PAUSED) throw PrintAdmissionBusy()
            guard()
            job.reviewMachining().also { check(it.checkpoint == null); guardMachining(it) }
        }
        guard()
        if (!approve(review)) return 201
        return retainedAction {
            guard()
            check(!recoveryMode.value && mutableMachiningReview.value == null)
            guardMachining(review)
            checkNotNull(session).confirmMachining(review, guardMachining, guard)
        }.awaitResult()
    }

    fun cancelMachiningReview() { mutableMachiningReview.value = null }

    fun confirmMachining(review: MachiningReview) = action {
        check(mutableMachiningReview.compareAndSet(review, null)) { "Review this job again" }
        val job = checkNotNull(session)
        if (review.phase == JobPhase.READY) {
            check((review.checkpoint != null) == recoveryMode.value)
            check(review.checkpoint == null || recoveryAvailable.value)
        }
        guardMachining(review)
        job.confirmMachining(review, guardMachining)
        if (review.checkpoint != null) handleRecoveryRefusal(job)
    }

    fun reviewStart(mode: BedHeatMode = startBedMode.value) = action(ActionPolicy.SETTINGS) {
        mutableStartBedMode.value = mode
        reviewPreparedStart()
    }

    private suspend fun reviewPreparedStart() {
        mutableStartReview.value = null
        val job = requireNotNull(session)
        check(job.state.value.identity?.workType == WorkType.FDM) { "Bed settings require an FDM file" }
        check(job.state.value.connected && job.state.value.phase == JobPhase.READY && !recoveryMode.value)
        val modules = job.query(ReadOnlyCommands.modules())
        val head = modules.single { it.status == 2 && it.deviceId in FDM_HEAD_IDS }
        val fdm = job.query(ReadOnlyCommands.fdmStatus(head.key))
        val bed = job.query(ReadOnlyCommands.bedStatus(modules.single { it.status == 2 && it.deviceId == 515 }.key))
        synchronized(actionLock) {
            check(!closing && session === job && job.state.value.connected && job.state.value.phase == JobPhase.READY)
            mutableNozzleSlots.value = if (head.deviceId == 13) 2 else 1
            mutableStartReview.value = PrintStartReview(checkNotNull(metadata), head, fdm, bed)
        }
    }

    fun cancelStartReview() { mutableStartReview.value = null }
    fun continueStartReview() = action {
        val review = checkNotNull(mutableStartReview.value) { "Review the file before starting" }
        mutableStartReview.value = null
        check(!mutableRecoveryMode.value)
        val job = requireNotNull(session)
        requirePrintReady(job)
        job.start(review.bed.key, startBedMode.value) { guardPrintIdle(job) }
    }
    fun start() = action { startJob {} }
    private suspend fun startJob(beforeSend: () -> Unit): JobActionReceipt {
        mutableStartReview.value = null
        check(!mutableRecoveryMode.value)
        val job = requireNotNull(session)
        requirePrintReady(job)
        return job.start { guardPrintIdle(job); beforeSend() }
    }
    private suspend fun requirePrintReady(job: JobSession) {
        check(job.state.value.identity?.workType == WorkType.FDM) { "Machining requires local operator review" }
        check(checkNotNull(metadata).matchesWorkType(WorkType.FDM)) { "Expected FDM file" }
        val heads = job.query(ReadOnlyCommands.modules()).filter { it.deviceId in ALL_HEAD_IDS }
        check(heads.singleOrNull()?.let { it.status == 2 && it.deviceId in FDM_HEAD_IDS } == true) { "One online FDM head required" }
        job.requireIdleController()
        check(job.recoveryInfo().result == 208) { "Resolve controller recovery before starting a print" }
    }
    private fun guardPrintIdle(job: JobSession) {
        val report = job.controllerSession.controllerReports.value?.records?.singleOrNull()
        check(report?.mode == ControllerMode.IDLE && !report.motionQueued) {
            "Controller must remain idle without queued motion before Start"
        }
    }
    /** The bridge forwards peer0 bytes itself, after this owner has durably admitted the action. */
    suspend fun prepareRemoteForward(frame: SacpFrame, beforeSend: () -> Unit = {}): RemoteJobForward? {
        beforeSend()
        val job = requireNotNull(session)
        job.replayRemoteForward(frame)?.let { return it }
        if (frame.receiverId != 1 || frame.senderId != 0 || frame.attribute != 0 ||
            frame.commandSet != 0xac || frame.commandId !in REMOTE_ACTION_COMMANDS) return job.prepareRemoteForward(frame, beforeSend)
        val policy = if (frame.commandSet == 0xac && frame.commandId == 6 && frame.attribute == 0)
            ActionPolicy.STOP else ActionPolicy.DURABLE
        return retainedAction(policy) { requireNotNull(session).prepareRemoteForward(frame, beforeSend) }
    }
    fun observeRemoteFrame(frame: SacpFrame) { session?.observeRemoteFrame(frame) }
    internal suspend fun <T> remoteLaser(block: suspend (ControllerSession) -> T): T = retainedAction {
        val job = checkNotNull(session)
        check(canSelectRemoteFile && !job.state.value.emergencyStopReported)
        block(job.controllerSession)
    }

    fun remoteDisconnected(reason: String) { session?.remoteDisconnected(reason) }

    fun pause() = action { requireNotNull(session).pause() }
    fun resume() = action { requireNotNull(session).resume() }
    /** Dispatch belongs to the service. Only this caller waits for the exact native result, outside the busy gate. */
    suspend fun startAndAwait(beforeSend: () -> Unit): Int = retainedAction { startJob(beforeSend) }.awaitResult()
    val canSelectRemoteFile: Boolean get() = !recoveryMode.value && session?.state?.value?.let {
        (it.identity == null || it.identity?.workType == WorkType.FDM) && it.connected && it.phase in PREPARABLE_PHASES
    } == true
    /** File handoff and Start dispatch share one admission gate; selection alone cannot start a job. */
    suspend fun startFileAndAwait(artifact: JobArtifact, beforeSend: () -> Unit): Int =
        startFileAndAwait(artifact.directory, artifact.identity, beforeSend)

    suspend fun startFileAndAwait(directory: Path, identity: JobIdentity, beforeSend: () -> Unit): Int = retainedAction {
        if (identity.workType != WorkType.FDM || !canSelectRemoteFile) throw PrintAdmissionBusy()
        prepareJob(directory, identity)
        startJob(beforeSend)
    }.awaitResult()
    suspend fun resumeAndAwait(beforeSend: () -> Unit): Int =
        retainedAction { requireNotNull(session).resume(beforeSend) }.awaitResult()
    fun stop() = action(ActionPolicy.STOP) {
        // Keep the earlier settings command alive until Stop has been sent:
        // cancelling it first can abort the transport needed by Stop.
        requireNotNull(session).stop()
    }
    fun refreshTuning() = action(ActionPolicy.SETTINGS) { readTuning() }

    private suspend fun monitorMachining(job: JobSession) = coroutineScope {
        launch {
            machiningTelemetry.collectLatest { sample ->
                if (sample == null) return@collectLatest
                while (sample.fresh) delay(250)
                mutableMachiningTelemetry.compareAndSet(sample, null)
            }
        }
        while (isActive) {
            job.state.first { it.allowsJobSettings() }
            val version = synchronized(actionLock) {
                actionVersion.takeIf { session === job && !busy.value }
            }
            if (version == null) {
                delay(250)
                continue
            }
            // Finish any dispatched request before releasing a retained controller to another workflow.
            val sample = try {
                withContext(NonCancellable) { job.machiningTelemetry() }
            } catch (_: Exception) {
                ensureActive()
                null
            }
            synchronized(actionLock) {
                if (session === job && actionVersion == version && !busy.value) {
                    mutableMachiningTelemetry.value = sample?.takeIf {
                        job.state.value.phase == it.phase && job.state.value.allowsJobSettings()
                    }
                }
            }
            delay(1000)
        }
    }

    fun setMachiningSpeed(percent: Int) = changeMachining(MachiningAdjustment.SPEED, percent)
    fun setMachiningTarget(value: Int) = changeMachining(MachiningAdjustment.SPINDLE, value)

    private fun changeMachining(kind: MachiningAdjustment, value: Int) = action(ActionPolicy.SETTINGS) {
        val job = checkNotNull(session)
        val previous = checkNotNull(machiningTelemetry.value) { "Wait for live machining feedback" }
        mutableMachiningTelemetry.value = null
        val confirmed = job.adjustMachining(previous, kind, value)
        synchronized(actionLock) {
            if (session === job && !closing && !stopping && job.state.value.phase == confirmed.phase &&
                jobSettingsAllowed()) mutableMachiningTelemetry.value = confirmed
        }
    }

    fun prepareFilamentRefill() = action(ActionPolicy.SETTINGS) {
        val job = requireNotNull(session)
        check(job.state.value.canRefill)
        mutableFilamentRefill.value = null
        val values = tuning.value
        val key = if (job.state.value.idleRunout) {
            check(!recoveryMode.value || job.state.value.recoveryRefused && recoveryAvailable.value)
            val head = job.query(ReadOnlyCommands.modules()).single { it.status == 2 && it.deviceId in FDM_HEAD_IDS }
            job.controllerSession.subscribeFdmTelemetry()
            withTimeout(4000) { job.fdmReports.first { packet -> packet?.records?.any { it.key == head.key } == true } }
            head.key
        } else checkNotNull(values) { "Read adjustments before preparing refill" }.moduleKey
        telemetryState.snapshot = null // A partial write must not leave stale targets presented as confirmed.
        val updated = job.prepareFilament(key)
        val active = updated.extruders.singleOrNull { it.activeStatus == 1 }
        check(active != null && active.index in updated.extruders.indices) { "Controller must report one active nozzle" }
        if (session === job && job.state.value.canRefill) {
            if (values != null) telemetryState.snapshot = values.copy(fdm = updated)
            check(job.fdmReports.value?.records?.any { it.key == key } == true) { "A valid FDM report is required for refill guidance" }
            val guide = FilamentRefillGuidance(key, active, FilamentRefillStep.HEATING, updated.extruders.size)
            mutableFilamentRefill.value = advanceFilamentGuidance(guide, updated.extruders)
        }
    }

    fun loadFilament() = loadFilament(automatic = false)

    private fun loadFilament(automatic: Boolean) = action(ActionPolicy.SETTINGS) {
        if (automatic && filamentRefill.value?.let { it.step == FilamentRefillStep.READY && it.canLoad } != true) return@action
        val job = requireNotNull(session)
        check(job.state.value.canRefill) { "Filament loading requires a paused print or runout refusal" }
        val guide = checkNotNull(filamentRefill.value) { "Prepare refill before loading filament" }
        check(guide.canLoad) { "Wait for heating and the reported removal/insertion sequence before loading" }
        try {
            val result = job.loadFilament(guide.moduleKey, Extruder.entries[guide.nozzle.index])
            check(result == 0) { "Controller rejected filament loading ($result)" }
        } catch (failure: Throwable) {
            // Repeated telemetry must never retry a rejected or uncertain extrusion.
            mutableFilamentRefill.value = null
            throw failure
        }
        if (session === job && job.state.value.canRefill)
            mutableFilamentRefill.update { current ->
                current?.takeIf { it.moduleKey == guide.moduleKey && it.nozzle.index == guide.nozzle.index }
                    ?.copy(step = FilamentRefillStep.COMPLETE)
            }
    }

    /** Fixture effects use the same action gates as controller writes. */
    internal fun runFixture(settings: Boolean = false, mutate: suspend (JobSession) -> Unit) =
        action(if (settings) ActionPolicy.SETTINGS else ActionPolicy.DURABLE) {
            val job = requireNotNull(session)
            check(job.state.value.connected) { "Print session is disconnected" }
            withContext(Dispatchers.IO) { mutate(job) }
        }

    fun setWorkSpeed(percent: Int) = setTuning(PrintAdjustment.FEEDRATE, null, percent)
    fun setFlow(extruder: Int, percent: Int) = setTuning(PrintAdjustment.FLOW, extruder, percent)

    fun setNozzleTemperature(extruder: Int, celsius: Int) = changeAdjustment(
        validate = { require(extruder in 0 until it.extruders && celsius in it.nozzleRange) },
        write = { job, previous ->
            check(job.setNozzleTemperature(previous.moduleKey, Extruder.entries[extruder], celsius) == 0) {
                "Controller rejected nozzle temperature adjustment"
            }
        },
        refresh = { job, current -> current.copy(fdm = readVerifiedFdm(job, current.moduleKey, current.extruders)) },
        confirmed = { it.fdm.extruders.single { nozzle -> nozzle.index == extruder }.targetTemperature == celsius.toDouble() })

    fun setBedTemperature(celsius: Int) = changeAdjustment(
        validate = { require(celsius in 0..110) },
        write = { job, previous ->
            check(job.setBedTemperature(previous.bed.key, celsius) == 0) { "Controller rejected bed temperature adjustment" }
        },
        refresh = { job, current -> current.copy(bed = readVerifiedBed(job, current.bed.key)) },
        // Whole-bed heating is capped at 80°C by the source controller; show that actual result.
        confirmed = { it.bed.zones.single { zone -> zone.index == 0 }.targetTemperature ==
            if (it.bed.workMode == 1) celsius.coerceAtMost(80) else celsius })

    fun setPartCooling(percent: Int) = changeAdjustment(
        validate = { require(percent in 0..100) },
        write = { job, previous ->
            repeat(previous.extruders) { index ->
                check(job.setFan(previous.moduleKey, FdmFan.entries[index], percent * 255 / 100) == 0) {
                    "Controller rejected part cooling adjustment for fan $index"
                }
            }
        },
        refresh = { job, current -> current.copy(fdm = readVerifiedFdm(job, current.moduleKey, current.extruders)) },
        confirmed = { actual -> (0 until actual.extruders).all { index ->
            actual.fdm.fans.single { it.index == index }.speed == percent * 255 / 100
        } })

    fun setLiveZOffset(extruder: Int, milliunits: Int) = changeAdjustment(
        validate = { require(extruder in 0 until it.extruders && milliunits in -500..500) },
        write = { job, previous ->
            val result = job.setLiveZOffset(previous.moduleKey, Extruder.entries[extruder], FixedPoint(milliunits))
            check(result == 0) { "Controller rejected live Z offset ($result)" }
        },
        refresh = { job, current -> current.copy(liveZ = readVerifiedLiveZ(job, current.moduleKey, current.extruders)) },
        confirmed = { actual ->
            // Native stores a float, then truncates float × 1000 for the query.
            val expected = ((milliunits.toFloat() / 1000f) * 1000f).toInt()
            FixedPoint.fromUnits(actual.liveZ.single { it.extruder == extruder }.millimeters).milliunits == expected
        })

    fun setFilamentDetection(enabled: Boolean) = changeAdjustment(
        validate = {},
        write = { job, previous ->
            val result = job.setFilamentDetection(previous.moduleKey, enabled)
            check(result == 0) { "Controller rejected filament detection setting ($result)" }
        },
        refresh = { job, current -> current.copy(filamentDetectionEnabled = job.readFilamentDetection(current.moduleKey)) },
        confirmed = { it.filamentDetectionEnabled == enabled })

    /** Optional accessory failures never invalidate core toolhead telemetry. */
    fun refreshAccessories(): Boolean = synchronized(actionLock) {
        if (busy.value || closing || !jobSettingsAllowed() || accessoryRefresh?.isActive == true) return@synchronized false
        val job = requireNotNull(session)
        accessoryRefresh = scope.launch {
            try {
                val current = readAccessories(job)
                if (session === job && jobSettingsAllowed()) mutableAccessories.value = current
            } catch (failure: Exception) {
                ensureActive()
                if (session === job && jobSettingsAllowed()) mutableAccessories.value = mutableAccessories.value.copy(error = failure.message)
            }
        }
        true
    }

    private suspend fun readAccessories(job: JobSession): PrintAccessories {
        val modules = job.query(ReadOnlyCommands.modules())
        val enclosure = modules.singleOrNull { it.deviceId in ENCLOSURE_DEVICE_IDS }
        val purifier = modules.singleOrNull { it.deviceId == 7 }
        val errors = mutableListOf<String>()
        suspend fun <T> read(module: ModuleInfo?, name: String, command: (Int) -> ReadOnlyRequest<T>): T? {
            if (module == null) return null
            return try {
                check(module.status == 2) { "$name unavailable (status ${module.status})" }
                job.query(command(module.key))
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                errors += failure.message ?: "$name query failed"
                null
            }
        }
        return PrintAccessories(enclosure != null || purifier != null,
            read(enclosure, "Enclosure", ReadOnlyCommands::enclosureStatus),
            read(purifier, "Air purifier", ReadOnlyCommands::purifierStatus),
            errors.takeIf { it.isNotEmpty() }?.joinToString("; "))
    }

    private fun enclosure(value: PrintAccessories) = checkNotNull(value.enclosure) { value.error ?: "Enclosure unavailable" }
        .also { check(it.status == 2) { "Enclosure unavailable (status ${it.status})" } }
    private fun purifier(value: PrintAccessories) = checkNotNull(value.purifier) { value.error ?: "Air purifier unavailable" }
        .also { check(it.status == 2) { "Air purifier unavailable (status ${it.status})" } }

    fun setEnclosureLight(enabled: Boolean) = changeAccessory(
        write = { job, current -> job.setEnclosureLight(enclosure(current).key, if (enabled) 100 else 0) },
        confirmed = { enclosure(it).lightLevel == if (enabled) 100 else 0 })
    fun setEnclosureFan(enabled: Boolean) = changeAccessory(
        write = { job, current -> job.setEnclosureFan(enclosure(current).key, if (enabled) 100 else 0) },
        confirmed = { enclosure(it).fanSpeed == if (enabled) 100 else 0 })
    fun setPurifierEnabled(enabled: Boolean) = changeAccessory(
        write = { job, current ->
            val reported = purifier(current)
            check(reported.externalPower) { "Air purifier external power is disconnected" }
            job.setPurifierEnabled(reported.key, enabled)
        },
        confirmed = { current ->
            val reported = purifier(current)
            check(reported.externalPower) { "Air purifier external power is disconnected" }
            reported.fanWorking == enabled
        })
    fun setPurifierGear(gear: Int) = changeAccessory(
        write = { job, current ->
            require(gear in 1..3)
            job.setPurifierGear(purifier(current).key, PurifierGear.entries[gear])
        }, confirmed = { purifier(it).fanGear == gear })

    private fun changeAccessory(write: suspend (JobSession, PrintAccessories) -> Int,
        confirmed: (PrintAccessories) -> Boolean) = action(ActionPolicy.SETTINGS) {
        check(jobSettingsAllowed())
        val job = requireNotNull(session)
        val result = write(job, readAccessories(job))
        check(result == 0) { "Controller rejected accessory adjustment ($result)" }
        // Purifier ACK means CAN send accepted; its module feedback arrives asynchronously.
        repeat(MAX_ACCESSORY_POLL_ATTEMPTS) {
            check(jobSettingsAllowed()) { "Job changed while waiting for accessory feedback" }
            val current = readAccessories(job)
            check(session === job && jobSettingsAllowed()) { "Job changed while reading accessory feedback" }
            mutableAccessories.value = current
            if (confirmed(current)) return@action
            delay(ACCESSORY_POLL_MS)
        }
        error("Accessory adjustment timed out waiting for feedback")
    }

    private fun JobState.allowsJobSettings() = identity != null && connected && !emergencyStopReported &&
        phase in ACTIVE_PHASES

    private fun jobSettingsAllowed() = session?.state?.value?.allowsJobSettings() == true

    private fun tuningAllowed() = jobSettingsAllowed() && session?.state?.value?.identity?.workType == WorkType.FDM

    private fun updateTelemetry(job: JobSession, update: () -> Unit) = synchronized(actionLock) {
        // Wait for the next fresh packet rather than replaying cached data over a confirmed query.
        if (session === job && !busy.value && job.state.value.connected &&
            job.state.value.phase in ACTIVE_PHASES) update()
    }

    private suspend fun readVerifiedPercent(job: JobSession, kind: PrintAdjustment, moduleKey: Int, extruders: Int): List<Int> {
        val label = if (kind == PrintAdjustment.FEEDRATE) "work speed" else "flow"
        val reply = job.readPercent(kind, moduleKey)
        check(reply.result == 0) { "Controller rejected $label query (${reply.result})" }
        val values = requireNotNull(reply.values)
        check(values.size >= extruders) { "Controller returned incomplete adjustment values" }
        return values
    }

    private suspend fun readVerifiedFdm(job: JobSession, moduleKey: Int, extruders: Int): FdmStatus {
        val fdm = job.query(ReadOnlyCommands.fdmStatus(moduleKey))
        check((0 until extruders).all { index -> fdm.extruders.any { it.index == index } && fdm.fans.any { it.index == index } }) {
            "Controller returned incomplete nozzle or fan values"
        }
        return fdm
    }

    private suspend fun readVerifiedBed(job: JobSession, bedKey: Int): BedStatus {
        val bed = job.query(ReadOnlyCommands.bedStatus(bedKey))
        check(bed.zones.any { it.index == 0 } && bed.workMode in 0..1) { "Controller returned incomplete bed values" }
        return bed
    }

    private suspend fun readVerifiedLiveZ(job: JobSession, moduleKey: Int, extruders: Int) = run {
        val offsets = job.readLiveZOffsets(moduleKey)
        check(offsets.result == 0) { "Controller rejected live Z offset query (${offsets.result})" }
        val liveZ = requireNotNull(offsets.value)
        check((0 until extruders).all { index -> liveZ.any { it.extruder == index } }) { "Controller returned incomplete Z offsets" }
        liveZ
    }

    private suspend fun readTuning(): PrintTuningState = try {
        check(tuningAllowed()) { "Adjustments require a working or paused connected job" }
        val job = requireNotNull(session)
        val modules = job.query(ReadOnlyCommands.modules())
        mutableAccessories.value = mutableAccessories.value.copy(present = modules.any { it.deviceId in ACCESSORY_DEVICE_IDS })
        val head = modules.single { it.status == 2 && it.deviceId in FDM_HEAD_IDS }
        val count = if (head.deviceId == 13) 2 else 1
        mutableNozzleSlots.value = count
        job.subscribePrintTelemetry()
        check(tuningAllowed()) { "Job changed while reading adjustments" }
        val speed = readVerifiedPercent(job, PrintAdjustment.FEEDRATE, head.key, count)
        check(tuningAllowed()) { "Job changed while reading adjustments" }
        val flow = readVerifiedPercent(job, PrintAdjustment.FLOW, head.key, count)
        check(tuningAllowed()) { "Job changed while reading adjustments" }
        val fdm = readVerifiedFdm(job, head.key, count)
        check(tuningAllowed()) { "Job changed while reading adjustments" }
        val bedModule = modules.single { it.status == 2 && it.deviceId == 515 }
        val bed = readVerifiedBed(job, bedModule.key)
        check(tuningAllowed()) { "Job changed while reading adjustments" }
        val liveZ = readVerifiedLiveZ(job, head.key, count)
        check(tuningAllowed()) { "Job changed while reading adjustments" }
        val sensorEnabled = job.readFilamentDetection(head.key)
        val values = PrintTuningState(head.key, count, speed, flow, fdm, bed, liveZ, sensorEnabled)
        check(tuningAllowed()) { "Job changed while reading adjustments" }
        telemetryState.snapshot = values
        values
    } catch (failure: Throwable) {
        telemetryState.snapshot = null
        throw failure
    }

    private fun changeAdjustment(validate: (PrintTuningState) -> Unit,
        write: suspend (JobSession, PrintTuningState) -> Unit,
        refresh: suspend (JobSession, PrintTuningState) -> PrintTuningState,
        confirmed: (PrintTuningState) -> Boolean) = action(ActionPolicy.SETTINGS) {
        check(tuningAllowed()) { "Adjustments require a working or paused connected job" }
        val previous = checkNotNull(tuning.value) { "Read controller adjustments before changing them" }
        validate(previous)
        var failure: Exception? = null
        val job = requireNotNull(session)
        try { write(job, previous) }
        catch (error: Exception) { currentCoroutineContext().ensureActive(); failure = error }
        // Partial dual-extruder writes also need readback; never present a draft as confirmed.
        if (tuningAllowed()) {
            val actual = try {
                refresh(job, previous).also {
                    check(tuningAllowed()) { "Job changed while reading adjustments" }
                    telemetryState.snapshot = it
                }
            } catch (readFailure: Throwable) {
                telemetryState.snapshot = null
                throw readFailure
            }
            if (failure == null) check(confirmed(actual)) { "Controller adjustment readback differs from the requested value" }
        } else if (failure == null) error("Job changed before adjustment readback")
        failure?.let { throw it }
    }

    private fun setTuning(kind: PrintAdjustment, extruder: Int?, percent: Int) = changeAdjustment(
        validate = {
            require(percent in kind.operatorRange)
            require(extruder == null || extruder in 0 until it.extruders)
        },
        write = { job, previous ->
            val targets = if (extruder == null) 0 until previous.extruders else extruder..extruder
            for (target in targets) {
                val result = job.setPercent(kind, previous.moduleKey, target, percent)
                check(result == 0) { "Controller rejected ${kind.name.lowercase()} adjustment for extruder $target ($result)" }
            }
        },
        refresh = { job, current ->
            val values = readVerifiedPercent(job, kind, current.moduleKey, current.extruders)
            if (kind == PrintAdjustment.FEEDRATE) current.copy(feedrate = values) else current.copy(flow = values)
        },
        confirmed = { actual ->
            val values = if (kind == PrintAdjustment.FEEDRATE) actual.feedrate else actual.flow
            val targets = if (extruder == null) 0 until actual.extruders else extruder..extruder
            targets.all { values[it] == percent }
        })

    /** Recheck under admission lock so a new remote print cannot be closed by stale UI. */
    internal fun closeStopped(expected: JobState): Boolean = synchronized(actionLock) {
        if (busy.value || session?.state?.value != expected || expected.phase != JobPhase.STOPPED) return false
        close()
        true
    }

    fun close() = synchronized(actionLock) {
        if (closing || actions.values.any { it == ActionPolicy.DECLINE }) return@synchronized
        closing = true
        mutableMachiningReview.value = null
        mutableStartReview.value = null
        ++actionVersion
        val previous = actions.keys.toList() + listOfNotNull(accessoryRefresh, initialization)
        updateActionGates()
        scope.launch {
            try {
                // Cancel every writer before joining any of them. A superseded
                // settings action still belongs to this owner after priority Stop.
                previous.forEach { it.cancel() }
                previous.joinAll()
                // A terminal notification can arrive before its collector reserves the write.
                // Keep that collector alive until the terminal journal transition has settled.
                if (terminalPending()) terminalSettled.first {
                    it && (!terminalPending() || session?.state?.value?.connected != true)
                }
                var unsubscribeFailure: Exception? = null
                try { session?.close() }
                catch (failure: Exception) { ensureActive(); unsubscribeFailure = failure }
                collectors?.cancelAndJoin()
                // ControllerSession closes/joins transport even if unsubscribe acknowledgement fails.
                // Local close never erases native recovery or its durable action intent.
                runInterruptible(Dispatchers.IO) {
                    val recorded = journal.read()
                    if (artifactId != null && !recoveryMode.value && recoveryIntent.read() == null &&
                        (recorded == null || recorded.artifactId == artifactId && recorded.phase in RESTORABLE_PHASES))
                        journal.clear()
                }
                resetWorkspace()
                unsubscribeFailure?.let { mutableError.value = "Connection closed; telemetry unsubscribe unconfirmed: ${it.message}" }
            } catch (failure: Exception) { ensureActive(); mutableError.value = failure.message }
            finally {
                // A waiting workflow may claim the controller as soon as busy becomes false.
                try { foreground(false) }
                finally { synchronized(actionLock) { closing = false; updateActionGates() } }
            }
        }
        Unit
    }

    private fun resetWorkspace() {
        collectors = null; session = null; recoveryInfo = null; artifactId = null
        normalStartPending = false
        recordedTerminal = null
        accessoryRefresh = null
        mutableHasRecord.value = false; mutableRecoveryAvailable.value = false
        mutableDeclineRecoveryAvailable.value = false; mutableRecoveryMode.value = false
        mutableState.value = JobState(); mutableError.value = null
        mutableMachiningTelemetry.value = null
        telemetryState.snapshot = null
        mutableStartReview.value = null
        mutableFilamentRefill.value = null
        mutableAccessories.value = PrintAccessories()
        clock.restore(0)
        mutableObservedSeconds.value = null; mutableTimeline.value = null
        mutableActiveFile.value = null
    }

    private fun terminalPending(): Boolean {
        val current = session?.state?.value ?: return false
        return current.phase in TERMINAL_PHASES &&
            recordedTerminal != (current.identity to current.phase)
    }

    private fun updateActionGates() {
        mutableBusy.value = initializing || closing || recordingTerminal || terminalPending() || actions.isNotEmpty()
        mutableStopAvailable.value = !initializing && !closing && !recordingTerminal && !terminalPending() && !stopping &&
            actions.values.none { it in durablePolicies }
    }

    private suspend fun <T> retainedAction(policy: ActionPolicy = ActionPolicy.DURABLE, block: suspend () -> T): T {
        currentCoroutineContext().ensureActive()
        val result = CompletableDeferred<T>()
        val released = CompletableDeferred<Unit>()
        val task = launchAction(policy, released) {
            try { result.complete(block()) }
            catch (failure: Throwable) { result.completeExceptionally(failure); throw failure }
        } ?: throw PrintAdmissionBusy()
        task.invokeOnCompletion { cause -> if (cause != null) result.completeExceptionally(cause) }
        // A caller can immediately request the same connection. Return only after
        // this action has released its slot, even when the caller uses another dispatcher.
        released.await()
        return result.await()
    }

    private fun action(policy: ActionPolicy = ActionPolicy.DURABLE, block: suspend () -> Unit) {
        launchAction(policy, block = block)
    }

    private fun launchAction(policy: ActionPolicy, released: CompletableDeferred<Unit>? = null,
        block: suspend () -> Unit): Job? = synchronized(actionLock) {
        if (closing || recordingTerminal || terminalPending() ||
            (if (policy == ActionPolicy.STOP) !stopAvailable.value else busy.value)) return@synchronized null
        val version = ++actionVersion
        if (policy == ActionPolicy.STOP) stopping = true
        mutableError.value = null
        val pending = scope.launch(start = CoroutineStart.LAZY) {
            try { block() }
            catch (failure: Exception) {
                ensureActive()
                synchronized(actionLock) {
                    if (version == actionVersion) mutableError.value = failure.message ?: "Print action failed"
                }
            }
        }
        actions[pending] = policy
        pending.invokeOnCompletion {
            synchronized(actionLock) {
                actions.remove(pending)
                if (policy == ActionPolicy.STOP) stopping = false
                updateActionGates()
            }
            released?.complete(Unit)
        }
        updateActionGates()
        pending.start()
        pending
    }
    companion object {
        // Stock Enclosure.subscribeEnclosureInfo / AirPurifier.subscribeAirPurifierStatusChange: 1000 ms.
        const val ACCESSORY_POLL_MS = 1000L
    }
}
