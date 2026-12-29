package dev.snapmaker.reloaded.control

import dev.snapmaker.reloaded.controller.FdmCommands
import dev.snapmaker.reloaded.controller.FixedPoint
import dev.snapmaker.reloaded.controller.MotionAxis
import dev.snapmaker.reloaded.protocol.AxisValue
import dev.snapmaker.reloaded.protocol.ModuleInfo
import dev.snapmaker.reloaded.protocol.ReadOnlyCommands
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/** ACCEPTED means ACK plus RAM readback, not print alignment or durable module storage. */
enum class XyOffsetPhase { READY, ACCEPTED, UNKNOWN }
data class XyOffsetState(
    val phase: XyOffsetPhase = XyOffsetPhase.READY,
    val busy: Boolean = false,
    val original: List<AxisValue>? = null,
    val requested: List<AxisValue>? = null,
    val observed: List<AxisValue>? = null,
    val xIndex: Int = 0,
    val yIndex: Int = 0,
    val error: String? = null,
)

/** One correction transaction on an already exclusively owned session. The caller owns discovery,
 * mode/subscription lifecycle and physical readiness, and must invalidate on loss or interruption.
 * [guard] runs under the session monitor before queries and again at each effect's wire dispatch.
 * It must reject stale modes, queued motion, lost ownership and observed restrictions.
 * No connection, heating, movement, mode entry/exit, retry or rollback is performed here.
 */
class XyOffsetAdjustment(
    private val session: ControllerSession,
    private val head: ModuleInfo,
    private val guard: () -> Unit,
) {
    init { require(head.deviceId == 13 && head.status == 2) { "XY offsets require an online dual head" } }
    private val mutableState = MutableStateFlow(XyOffsetState())
    val state = mutableState.asStateFlow()
    private var sent = false

    /** Read the baseline once. Selection changes always use this baseline, never an earlier preview. */
    suspend fun load() = action {
        check(state.value.original == null) { "Offset baseline is already loaded" }
        val original = readOffsets()
        update { checkReady(); copy(original = original, requested = original, observed = original) }
    }

    fun select(xIndex: Int, yIndex: Int) = synchronized(session) {
        check(!state.value.busy && state.value.phase == XyOffsetPhase.READY)
        require(xIndex in -10..10 && yIndex in -10..10) { "XY correction indices must be -10..10" }
        val original = checkNotNull(state.value.original) { "Load offsets before selecting corrections" }
        val requested = original.map { axis ->
            val index = when (axis.axis) { 0 -> xIndex; 1 -> yIndex; else -> 0 }
            val target = FixedPoint(Math.addExact(FixedPoint.fromUnits(axis.value).milliunits, index * 80))
            if (axis.axis < 2 && index != 0) FdmCommands.rightNozzleOffset(head.key, MotionAxis.entries[axis.axis], target)
            AxisValue(axis.axis, target.units)
        }
        mutableState.value = state.value.copy(xIndex = xIndex, yIndex = yIndex, requested = requested, error = null)
    }

    suspend fun apply() = action {
        val original = checkNotNull(state.value.original) { "Load offsets before applying" }
        val requested = checkNotNull(state.value.requested)
        var expected = original
        confirm(expected)
        for (axis in 0..1) {
            val target = requested.single { it.axis == axis }
            if (target == original.single { it.axis == axis }) continue
            val command = FdmCommands.rightNozzleOffset(head.key, MotionAxis.entries[axis], FixedPoint.fromUnits(target.value))
            val result = session.immediateCommand(command) {
                synchronized(session) { checkReady(); sent = true }
            }
            // Even a rejected CAN save can have changed RAM. Never infer rollback or retry it.
            check(result == 0) { "Nozzle-offset write reported failure ($result); RAM may have changed" }
            val observedValue = nativeOffsetReadback(FixedPoint.fromUnits(target.value))
            val readback = AxisValue(axis, observedValue.units)
            expected = expected.map { if (it.axis == axis) readback else it }
            confirm(expected)
        }
        update { checkReady(); copy(phase = XyOffsetPhase.ACCEPTED) }
    }

    /** Called synchronously by the owner for fault/mode/loss observations; clears never resume a plan. */
    fun invalidate(reason: String) = update {
        if (phase == XyOffsetPhase.ACCEPTED) copy(error = reason)
        else copy(phase = XyOffsetPhase.UNKNOWN, observed = null, error = reason)
    }

    private suspend fun confirm(expected: List<AxisValue>) {
        val observed = readOffsets()
        update { checkReady(); copy(observed = observed) }
        if (observed != expected) {
            invalidate("Nozzle offsets changed or did not match the requested write")
            error("Nozzle-offset readback mismatch")
        }
    }

    private suspend fun readOffsets(): List<AxisValue> {
        synchronized(session) { checkReady() }
        val modules = session.query(ReadOnlyCommands.modules())
        check(modules.singleOnlineFdmHead() == head) {
            "Toolhead inventory changed"
        }
        synchronized(session) { checkReady() }
        val offsets = session.query(ReadOnlyCommands.rightNozzleOffsets(head.key)).sortedBy { it.axis }
        synchronized(session) { checkReady() }
        return offsets
    }

    private fun checkReady() {
        check(session.connected && state.value.phase == XyOffsetPhase.READY) { "XY offset transaction is unavailable" }
        guard()
    }
    private fun update(block: XyOffsetState.() -> XyOffsetState) = synchronized(session) {
        mutableState.value = state.value.block()
    }
    private suspend fun action(block: suspend () -> Unit) {
        synchronized(session) {
            checkReady()
            check(!state.value.busy) { "An XY offset operation is already pending" }
            sent = false
            mutableState.value = state.value.copy(busy = true, error = null)
        }
        try { block() }
        catch (failure: Throwable) {
            if (sent) invalidate(failure.message ?: "Nozzle-offset write outcome is unknown")
            else update { copy(error = failure.message ?: "XY offset preparation failed") }
            if (sent && failure is CancellationException) withContext(NonCancellable) { session.abort() }
            throw failure
        } finally { update { sent = false; copy(busy = false) } }
    }
}
