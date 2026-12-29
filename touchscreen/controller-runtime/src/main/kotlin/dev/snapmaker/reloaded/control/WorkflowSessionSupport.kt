package dev.snapmaker.reloaded.control

import dev.snapmaker.reloaded.controller.BedCommands
import dev.snapmaker.reloaded.controller.ControllerCommand
import dev.snapmaker.reloaded.controller.CoordinateSystem
import dev.snapmaker.reloaded.controller.FixedPoint
import dev.snapmaker.reloaded.controller.MotionAxis
import dev.snapmaker.reloaded.controller.MotionCommands
import dev.snapmaker.reloaded.machine.FaultObservation
import dev.snapmaker.reloaded.protocol.BedStatus
import dev.snapmaker.reloaded.protocol.ControllerMode
import dev.snapmaker.reloaded.protocol.CoordinateInfo
import dev.snapmaker.reloaded.protocol.ExtruderInfo
import dev.snapmaker.reloaded.protocol.ModuleInfo
import dev.snapmaker.reloaded.protocol.ReadOnlyCommands
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlin.math.abs

internal val levelingRestrictions = setOf(0, 1, 2, 5, 8)
internal val movementRestrictions = setOf(0, 2, 8)
internal val heatingRestrictions = setOf(0, 1, 10)
internal val bedHeatingRestrictions = setOf(0, 4, 11)

internal fun isRestrictionBlocked(code: Int, blocked: Set<Int>): Boolean =
    code in blocked || (code !in 0..5 && code !in 8..14)

internal fun FaultObservation?.hasBlockedRestriction(blocked: Set<Int>): Boolean =
    blocked.isNotEmpty() && this?.restrictions?.any { isRestrictionBlocked(it, blocked) } == true

internal fun isNewerSequence(sequence: Int, previous: Int): Boolean =
    ((sequence - previous) and 0xffff) in 1..0x7fff

/** Source setter stores float(milliunits)/1000; getter truncates float*1000. */
internal fun nativeOffsetReadback(value: FixedPoint): FixedPoint =
    FixedPoint((value.milliunits.toFloat() / 1000f * 1000f).toInt())

internal fun List<ModuleInfo>.singleOnlineFdmHead(): ModuleInfo =
    checkNotNull(singleOrNull { it.status == 2 && it.deviceId in setOf(0, 13) }) { "Exactly one online FDM toolhead is required" }

internal fun List<ModuleInfo>.singleOptionalOnlineBed(): ModuleInfo? {
    var found: ModuleInfo? = null
    for (i in indices) {
        val m = this[i]
        if (m.status == 2 && m.deviceId == 515) { check(found == null) { "Ambiguous online bed" }; found = m }
    }
    return found
}

internal fun validDualExtruders(extruders: List<ExtruderInfo>, count: Int = 2, checkFilamentAndActiveRange: Boolean = false): Boolean {
    if (extruders.size != count) return false
    var seen = 0; var active = 0
    for (i in extruders.indices) {
        val e = extruders[i]
        if (e.index !in 0 until count) return false
        val bit = 1 shl e.index
        if ((seen and bit) != 0 || !e.currentTemperature.isFinite() || !e.targetTemperature.isFinite()) return false
        seen = seen or bit
        if (e.activeStatus == 1) active++
        if (checkFilamentAndActiveRange && (e.activeStatus !in 0..2 || e.filamentStatus !in 0..1 || !e.nozzleDiameter.isFinite())) return false
    }
    return seen == (1 shl count) - 1 && active == 1
}

internal fun validDualBed(bed: BedStatus, expectedKey: Int?): Boolean {
    if (bed.key != expectedKey || bed.workMode !in 0..1 || bed.zones.size != 2) return false
    var seen = 0
    for (i in bed.zones.indices) {
        val z = bed.zones[i]; val bit = 1 shl z.index
        if (z.index !in 0..1 || (seen and bit) != 0 || !z.currentTemperature.isFinite() || z.targetTemperature !in 0..110) return false
        seen = seen or bit
    }
    return seen == 0b11
}

internal suspend fun coolBedToZero(
    session: ControllerSession, bedKey: Int, immediate: suspend (ControllerCommand<Unit>) -> Unit, errorMessage: String = "Bed cooldown readback mismatch",
) {
    immediate(BedCommands.temperatureWithMode(bedKey, 0, null))
    val status = session.query(ReadOnlyCommands.bedStatus(bedKey))
    check(validDualBed(status, bedKey) && status.zones.all { it.targetTemperature == 0 }) { errorMessage }
}

internal suspend fun requireModel3FdmHardware(session: ControllerSession, requireDualHead: Boolean = false, requireBed: Boolean = false): Pair<ModuleInfo, ModuleInfo?> {
    check(session.query(ReadOnlyCommands.productInfo()).model == 3) { "Workflow requires Artisan model 3" }
    val modules = session.query(ReadOnlyCommands.modules())
    val head = modules.singleOnlineFdmHead().also { if (requireDualHead) check(it.deviceId == 13) { "Workflow requires dual head13" } }
    val bed = modules.singleOptionalOnlineBed()
    if (requireBed) checkNotNull(bed) { "Workflow requires an online heated bed" }
    return head to bed
}

internal suspend fun ensureMachineCoordinateSystem(session: ControllerSession, immediate: suspend (ControllerCommand<Unit>) -> Unit) {
    if (session.query(ReadOnlyCommands.coordinates()).coordinateSystem != 0) immediate(MotionCommands.coordinateSystem(CoordinateSystem.MACHINE))
}

internal fun axesWithinMilliunitTolerance(a: CoordinateInfo, b: CoordinateInfo, tolerance: Int = 1): Boolean =
    listOf(MotionAxis.X, MotionAxis.Y, MotionAxis.Z).all { axis ->
        abs(a.fixedAxis(axis).milliunits.toLong() - b.fixedAxis(axis).milliunits) <= tolerance
    }

internal class RejectedDispatch(val code: Int = 17) : IllegalStateException("Immediate rejection $code; explicit retry only after unchanged readback")

internal suspend inline fun ControllerSession.freshModeCheck(lock: Any, crossinline guard: () -> Unit) {
    nextControllerState()
    synchronized(lock) { guard() }
}

internal fun requireFreshIdleReport(session: ControllerSession) {
    val report = session.controllerReports.value?.records?.singleOrNull()
    check(report?.mode == ControllerMode.IDLE && !report.motionQueued) { "Controller must report IDLE without queued motion" }
}

internal suspend inline fun ControllerSession.attachStage(
    events: ControllerSession.Events, crossinline isAttached: () -> Boolean, crossinline onAttach: () -> Unit, crossinline rollback: suspend () -> Unit, block: suspend () -> Unit,
) {
    attach(events)
    try { onAttach(); block() }
    catch (failure: Throwable) {
        if (isAttached()) withContext(NonCancellable) { rollback(); detach(events) }
        throw failure
    }
}

/** Single-flight action reservation and NonCancellable cancellation/teardown gate. */
internal class SessionActionGate(private val lock: Any, private val defaultAbort: suspend () -> Unit = {}) {
    var operation: Job? = null; private set
    var closed: Boolean = false
    var sent: Boolean = false

    suspend fun run(
        checkStart: () -> Unit = {}, onStarted: () -> Unit = {}, abort: suspend () -> Unit = defaultAbort,
        onFailure: suspend (Throwable) -> Unit = {}, onFinally: () -> Unit = {}, block: suspend () -> Unit,
    ) {
        val owner = checkNotNull(currentCoroutineContext()[Job])
        synchronized(lock) { check(!closed && operation == null) { "Session is closed or another operation is pending" }; checkStart(); operation = owner; sent = false; onStarted() }
        try { block() }
        catch (failure: Throwable) {
            if (synchronized(lock) { sent } && failure is CancellationException) withContext(NonCancellable) { abort() }
            onFailure(failure); throw failure
        } finally { synchronized(lock) { operation = null; sent = false; onFinally() } }
    }

    suspend fun close(cancelMessage: String, onClosing: () -> Unit = {}, onAbort: suspend () -> Unit = defaultAbort, onFinally: suspend (hadOperation: Boolean) -> Unit = {}) {
        val owner = synchronized(lock) { closed = true; onClosing(); operation }
        withContext(NonCancellable) {
            try { if (owner != null) { owner.cancel(CancellationException(cancelMessage)); onAbort(); owner.join() } }
            finally { onFinally(owner != null) }
        }
    }
}
