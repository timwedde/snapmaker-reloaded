package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.runtime.Immutable
import dev.snapmaker.reloaded.job.*
import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.controller.BedHeatMode
import dev.snapmaker.reloaded.controller.Extruder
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
import dev.snapmaker.reloaded.protocol.EnclosureStatus
import dev.snapmaker.reloaded.protocol.PurifierStatus
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.file.Path

internal val FDM_HEAD_IDS = setOf(0, 13)
private val ALL_HEAD_IDS = setOf(0, 1, 2, 13, 14, 15, 19, 20, 23)
private val RESTORABLE_PHASES = setOf(JobPhase.READY, JobPhase.COMPLETED, JobPhase.STOPPED)
private val PREPARABLE_PHASES = setOf(JobPhase.EMPTY, JobPhase.READY, JobPhase.COMPLETED, JobPhase.STOPPED)
private val TERMINAL_PHASES = setOf(JobPhase.COMPLETED, JobPhase.STOPPED)
private val ACTIVE_PHASES = setOf(JobPhase.WORKING, JobPhase.PAUSED)
private val REMOTE_ACTION_COMMANDS = setOf(4, 5, 6)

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
    private val actionLock = Any()
    private val accessoryController = PrintAccessoryController(
        scope = scope,
        actionLock = actionLock,
        currentSession = { session },
        isBusyOrClosing = { busy.value || closing },
        settingsAllowed = ::jobSettingsAllowed,
        runSettingsAction = { block -> action(ActionPolicy.SETTINGS, block) },
    )
    private val tuningController = PrintTuningController(
        currentSession = { session },
        tuningAllowed = ::tuningAllowed,
        onAccessoryPresent = accessoryController::markPresent,
        onNozzleSlots = { mutableNozzleSlots.value = it },
        runSettingsAction = { block -> action(ActionPolicy.SETTINGS, block) },
    )
    // Only the layout survives transient telemetry loss. Never reuse readings for an adjustment.
    private val mutableNozzleSlots = MutableStateFlow(1)
    val nozzleSlots = mutableNozzleSlots.asStateFlow()
    val tuning = tuningController.values
    val unavailableTelemetry = tuningController.unavailable
    private val mutableFilamentRefill = MutableStateFlow<FilamentRefillGuidance?>(null)
    /** Ephemeral sensor guidance and software completion, never proof of physical passage. */
    val filamentRefill = mutableFilamentRefill.asStateFlow()
    val accessories = accessoryController.accessories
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
    private var artifactId: String? = null
    @Volatile private var session: JobSession? = null
    private var recoveryInfo: RecoveryInfo? = null
    private var collectors: Job? = null
    private enum class ActionPolicy { DURABLE, DECLINE, SETTINGS, STOP }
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
            accessoryController.activeRefresh?.join()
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
                    if (packet != null) updateTelemetry(job) { tuningController.updateNozzles(reports) }
                    if (session === job) mutableFilamentRefill.update { guide ->
                        if (guide == null || !job.state.value.canRefill) null
                        else reports.singleOrNull { it.key == guide.moduleKey }?.let { report ->
                            advanceFilamentGuidance(guide, report.extruders)
                        }
                    }
                }
            }
            launch { job.bedReports.collect { packet ->
                if (packet != null) updateTelemetry(job) { tuningController.updateBed(packet.records) }
            } }
            launch { job.fanReports.collect { packet ->
                if (packet != null) updateTelemetry(job) { tuningController.updateFans(packet.records) }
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
                        actions.keys.toList() + listOfNotNull(accessoryController.activeRefresh)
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
                        tuningController.snapshot = null
                        accessoryController.clear()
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
    fun refreshTuning() = tuningController.refresh()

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
        tuningController.snapshot = null // A partial write must not leave stale targets presented as confirmed.
        val updated = job.prepareFilament(key)
        val active = updated.extruders.singleOrNull { it.activeStatus == 1 }
        check(active != null && active.index in updated.extruders.indices) { "Controller must report one active nozzle" }
        if (session === job && job.state.value.canRefill) {
            if (values != null) tuningController.snapshot = values.copy(fdm = updated)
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

    fun setWorkSpeed(percent: Int) = tuningController.setWorkSpeed(percent)
    fun setFlow(extruder: Int, percent: Int) = tuningController.setFlow(extruder, percent)
    fun setNozzleTemperature(extruder: Int, celsius: Int) = tuningController.setNozzleTemperature(extruder, celsius)
    fun setBedTemperature(celsius: Int) = tuningController.setBedTemperature(celsius)
    fun setPartCooling(percent: Int) = tuningController.setPartCooling(percent)
    fun setLiveZOffset(extruder: Int, milliunits: Int) = tuningController.setLiveZOffset(extruder, milliunits)
    fun setFilamentDetection(enabled: Boolean) = tuningController.setFilamentDetection(enabled)

    /** Optional accessory failures never invalidate core toolhead telemetry. */
    fun refreshAccessories(): Boolean = accessoryController.refresh()
    fun setEnclosureLight(enabled: Boolean) = accessoryController.setEnclosureLight(enabled)
    fun setEnclosureFan(enabled: Boolean) = accessoryController.setEnclosureFan(enabled)
    fun setPurifierEnabled(enabled: Boolean) = accessoryController.setPurifierEnabled(enabled)
    fun setPurifierGear(gear: Int) = accessoryController.setPurifierGear(gear)

    private fun JobState.allowsJobSettings() = identity != null && connected && !emergencyStopReported &&
        phase in ACTIVE_PHASES

    private fun jobSettingsAllowed() = session?.state?.value?.allowsJobSettings() == true

    private fun tuningAllowed() = jobSettingsAllowed() && session?.state?.value?.identity?.workType == WorkType.FDM

    private fun updateTelemetry(job: JobSession, update: () -> Unit) = synchronized(actionLock) {
        // Wait for the next fresh packet rather than replaying cached data over a confirmed query.
        if (session === job && !busy.value && job.state.value.connected &&
            job.state.value.phase in ACTIVE_PHASES) update()
    }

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
        val previous = actions.keys.toList() + listOfNotNull(accessoryController.activeRefresh, initialization)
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
        accessoryController.reset()
        mutableHasRecord.value = false; mutableRecoveryAvailable.value = false
        mutableDeclineRecoveryAvailable.value = false; mutableRecoveryMode.value = false
        mutableState.value = JobState(); mutableError.value = null
        mutableMachiningTelemetry.value = null
        tuningController.snapshot = null
        mutableStartReview.value = null
        mutableFilamentRefill.value = null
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
