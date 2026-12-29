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
import dev.snapmaker.reloaded.protocol.ProductInfo
import dev.snapmaker.reloaded.protocol.ReadOnlyCommands
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlin.math.abs

val levelingRestrictions = setOf(0, 1, 2, 5, 8)
val movementRestrictions = setOf(0, 2, 8)
val homeRestrictions = setOf(0, 2, 8, 14)
val heatingRestrictions = setOf(0, 1, 10)
val bedHeatingRestrictions = setOf(0, 4, 11)

val fdmHeadIds = setOf(0, 13)
val cncHeadIds = setOf(1, 15)
val headIds = setOf(0, 1, 2, 13, 14, 15, 19, 20, 23)
private val supportedBrassNozzleDiameters = setOf(0.2, 0.4, 0.6, 0.8)

fun isRestrictionBlocked(code: Int, blocked: Set<Int>): Boolean =
    code in blocked || (code !in 0..5 && code !in 8..14)

fun FaultObservation?.hasBlockedRestriction(blocked: Set<Int>): Boolean =
    blocked.isNotEmpty() && this?.restrictions?.any { isRestrictionBlocked(it, blocked) } == true

fun isNewerSequence(sequence: Int, previous: Int): Boolean =
    ((sequence - previous) and 0xffff) in 1..0x7fff

/** Source setter stores float(milliunits)/1000; getter truncates float*1000. */
fun nativeOffsetReadback(value: FixedPoint): FixedPoint =
    FixedPoint((value.milliunits.toFloat() / 1000f * 1000f).toInt())

fun sameProduct(a: ProductInfo, b: ProductInfo): Boolean =
    a.model == b.model && a.hardwareVersion == b.hardwareVersion &&
        a.serialNumber == b.serialNumber && a.productSerialNumber == b.productSerialNumber

fun ExtruderInfo.hasSupportedDualNozzle(): Boolean =
    nozzleType == 2 && nozzleDiameter == 0.4 || nozzleType == 1 && nozzleDiameter in supportedBrassNozzleDiameters

fun List<ModuleInfo>.onlyHead(): ModuleInfo {
    val head = singleOrNull { it.deviceId in headIds }
    check(head != null && head.status == 2 && distinctBy { it.key }.size == size) {
        "Expected one online toolhead with unique module keys"
    }
    return head
}

fun List<ModuleInfo>.singleOnlineFdmHead(): ModuleInfo =
    checkNotNull(singleOrNull { it.status == 2 && it.deviceId in fdmHeadIds }) { "Exactly one online FDM toolhead is required" }

fun List<ModuleInfo>.singleOptionalOnlineBed(): ModuleInfo? {
    var found: ModuleInfo? = null
    for (i in indices) {
        val m = this[i]
        if (m.status == 2 && m.deviceId == 515) { check(found == null) { "Ambiguous online bed" }; found = m }
    }
    return found
}

fun validDualExtruders(extruders: List<ExtruderInfo>, count: Int = 2, checkFilamentAndActiveRange: Boolean = false): Boolean {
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

fun validDualBed(bed: BedStatus, expectedKey: Int?): Boolean {
    if (bed.key != expectedKey || bed.workMode !in 0..1 || bed.zones.size != 2) return false
    var seen = 0
    for (i in bed.zones.indices) {
        val z = bed.zones[i]; val bit = 1 shl z.index
        if (z.index !in 0..1 || (seen and bit) != 0 || !z.currentTemperature.isFinite() || z.targetTemperature !in 0..110) return false
        seen = seen or bit
    }
    return seen == 0b11
}

suspend fun coolBedToZero(
    session: ControllerSession, bedKey: Int, immediate: suspend (ControllerCommand<Unit>) -> Unit, errorMessage: String = "Bed cooldown readback mismatch",
) {
    immediate(BedCommands.temperatureWithMode(bedKey, 0, null))
    val status = session.query(ReadOnlyCommands.bedStatus(bedKey))
    check(validDualBed(status, bedKey) && status.zones.all { it.targetTemperature == 0 }) { errorMessage }
}

suspend fun requireModel3FdmHardware(session: ControllerSession, requireDualHead: Boolean = false, requireBed: Boolean = false): Pair<ModuleInfo, ModuleInfo?> {
    check(session.query(ReadOnlyCommands.productInfo()).model == 3) { "Workflow requires Artisan model 3" }
    val modules = session.query(ReadOnlyCommands.modules())
    val head = modules.singleOnlineFdmHead().also { if (requireDualHead) check(it.deviceId == 13) { "Workflow requires dual head13" } }
    val bed = modules.singleOptionalOnlineBed()
    if (requireBed) checkNotNull(bed) { "Workflow requires an online heated bed" }
    return head to bed
}

suspend fun ensureMachineCoordinateSystem(session: ControllerSession, immediate: suspend (ControllerCommand<Unit>) -> Unit) {
    if (session.query(ReadOnlyCommands.coordinates()).coordinateSystem != 0) immediate(MotionCommands.coordinateSystem(CoordinateSystem.MACHINE))
}

fun axesWithinMilliunitTolerance(a: CoordinateInfo, b: CoordinateInfo, tolerance: Int = 1): Boolean =
    listOf(MotionAxis.X, MotionAxis.Y, MotionAxis.Z).all { axis ->
        abs(a.fixedAxis(axis).milliunits.toLong() - b.fixedAxis(axis).milliunits) <= tolerance
    }

class RejectedDispatch(val code: Int = 17) : IllegalStateException("Immediate rejection $code; explicit retry only after unchanged readback")

fun checkDispatchResult(code: Int, reject17: Boolean = false, label: String = "operation", onResult: (Int) -> Unit = {}) {
    onResult(code)
    if (code == 17 && reject17) throw RejectedDispatch(code)
    check(code == 0) { "Controller reported $label failure ($code)" }
}

suspend fun ControllerSession.dispatchImmediate(
    command: ControllerCommand<Unit>,
    gate: SessionActionGate,
    reject17: Boolean = false,
    label: String = "operation",
    onResult: (Int) -> Unit = {},
    beforeSend: (sequence: Int) -> Unit,
) {
    val code = immediateCommand(command) { sequence ->
        synchronized(this) { beforeSend(sequence); gate.sent = true }
    }
    checkDispatchResult(code, reject17 = reject17, label = label, onResult = onResult)
}

suspend fun <T> ControllerSession.dispatchCompleted(
    command: ControllerCommand<T>,
    gate: SessionActionGate,
    label: String = "operation",
    onResult: (Int) -> Unit = {},
    rejectImmediate: (Int) -> Boolean = { false },
    guard: () -> Unit,
    beforeSend: () -> Unit = {},
    onImmediate: (Int) -> Unit = {},
): T {
    var immediateCode: Int? = null
    val reply = completedCommand(
        command,
        guard = guard,
        beforeSend = { gate.sent = true; beforeSend() },
        onImmediate = { immediateCode = it; onImmediate(it) },
    )
    val rejected = immediateCode?.takeIf(rejectImmediate)
    if (rejected != null) {
        onResult(rejected)
        throw RejectedDispatch(rejected)
    }
    checkDispatchResult(reply.result, label = label, onResult = onResult)
    return checkNotNull(reply.value) { "Missing $label completion" }
}

suspend inline fun ControllerSession.freshModeCheck(lock: Any, crossinline guard: () -> Unit) {
    nextControllerState()
    synchronized(lock) { guard() }
}

fun requireFreshIdleReport(session: ControllerSession) {
    val report = session.controllerReports.value?.records?.singleOrNull()
    check(report?.mode == ControllerMode.IDLE && !report.motionQueued) { "Controller must report IDLE without queued motion" }
}

suspend fun ControllerSession.attachStage(
    events: ControllerSession.Events,
    gate: SessionActionGate,
    isAttached: () -> Boolean,
    setAttached: (Boolean) -> Unit,
    onConnected: (FaultObservation?) -> Unit,
    onRollback: suspend () -> Unit = {},
    block: suspend () -> Unit,
) {
    attach(events)
    try {
        synchronized(this) {
            setAttached(true)
            check(!gate.closed && connected) { "Controller disconnected during stage attachment" }
            onConnected(faults.value)
        }
        block()
    } catch (failure: Throwable) {
        if (isAttached()) withContext(NonCancellable) {
            onRollback()
            setAttached(false)
            detach(events)
        }
        throw failure
    }
}

/** Single-flight action reservation and NonCancellable cancellation/teardown gate. */
class SessionActionGate(private val lock: Any, private val defaultAbort: suspend () -> Unit = {}) {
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
