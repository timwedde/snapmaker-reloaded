package dev.snapmaker.reloaded.simulator

import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.protocol.FaultNotification
import dev.snapmaker.reloaded.protocol.MachineFault
import dev.snapmaker.reloaded.protocol.ModuleInfo
import dev.snapmaker.reloaded.protocol.ReadOnlyCommands
import dev.snapmaker.reloaded.protocol.SacpCodec
import dev.snapmaker.reloaded.protocol.SacpFrame
import dev.snapmaker.reloaded.protocol.SacpStreamDecoder
import dev.snapmaker.reloaded.protocol.payload
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertNotNull
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

/** Decodes, inspects, and optionally rewrites complete SACP frames over a peer transport. */
internal class InterceptingTransport(
    private val peer: ByteTransport,
    private val readBufferSize: Int = 4096,
    private val onOutgoing: (SacpFrame) -> SacpFrame? = { it },
    private val afterOutgoing: (List<SacpFrame>) -> Unit = {},
    private val onIncoming: (SacpFrame) -> List<SacpFrame> = { listOf(it) },
) : ByteTransport {
    private val incoming = SacpStreamDecoder()
    private val outgoing = SacpStreamDecoder()
    private val pending = ArrayDeque<Byte>()

    override fun read(buffer: ByteArray): Int {
        while (pending.isEmpty()) {
            val raw = ByteArray(readBufferSize)
            val count = peer.read(raw)
            if (count <= 0) return count
            for (frame in incoming.feed(raw, 0, count)) {
                for (mapped in onIncoming(frame)) {
                    for (b in SacpCodec.encode(mapped)) pending.addLast(b)
                }
            }
        }
        val count = minOf(buffer.size, pending.size)
        for (i in 0 until count) buffer[i] = pending.removeFirst()
        return count
    }

    override fun write(bytes: ByteArray) {
        val frames = outgoing.feed(bytes)
        if (frames.isEmpty()) {
            peer.write(bytes)
            return
        }
        val rewritten = ByteArrayOutputStream()
        for (frame in frames) {
            val mapped = onOutgoing(frame) ?: continue
            rewritten.write(SacpCodec.encode(mapped))
        }
        if (rewritten.size() > 0) peer.write(rewritten.toByteArray())
        afterOutgoing(frames)
    }

    override fun close() = peer.close()
}

internal open class BaseSessionFixture(
    scenario: JobScenario = JobScenario.NORMAL,
    recovery: SimulatedRecoveryRecord? = null,
    toolheadId: Int = 13,
    hotendIds: List<Int> = listOf(0, 0),
    coldBootAmbientCelsius: Double? = null,
    dryer: SimulatedDryerState? = null,
    emergencyButtonPressed: Boolean? = null,
    rotary: Boolean = false,
    laserLocked: Boolean = false,
    stockInventory: Boolean = false,
    onRecoveryCleared: () -> Unit = {},
) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val reportScope = SimulationReportClock(scope).scope
    val peer = SimulatedJobController(
        scenario = scenario,
        recovery = recovery,
        toolheadId = toolheadId,
        subscriptionScope = reportScope,
        hotendIds = hotendIds,
        coldBootAmbientCelsius = coldBootAmbientCelsius,
        dryer = dryer,
        emergencyButtonPressed = emergencyButtonPressed,
        rotary = rotary,
        laserLocked = laserLocked,
        stockInventory = stockInventory,
        onRecoveryCleared = onRecoveryCleared,
    )
    val requests = CopyOnWriteArrayList<SacpFrame>()

    fun count(set: Int, id: Int): Int =
        requests.count { it.attribute == 0 && it.commandSet == set && it.commandId == id }

    fun commands(set: Int, id: Int): List<SacpFrame> =
        requests.filter { it.attribute == 0 && it.commandSet == set && it.commandId == id }

    protected fun intercept(
        target: ByteTransport = peer,
        readBufferSize: Int = 4096,
        log: MutableList<SacpFrame>? = requests,
        logAllFrames: Boolean = false,
        onOutgoing: (SacpFrame) -> SacpFrame? = { it },
        afterOutgoing: (List<SacpFrame>) -> Unit = {},
        onIncoming: (SacpFrame) -> List<SacpFrame> = { listOf(it) },
    ): InterceptingTransport = InterceptingTransport(
        peer = target,
        readBufferSize = readBufferSize,
        onOutgoing = { frame ->
            if (log != null && (logAllFrames || frame.attribute == 0)) log.add(frame)
            onOutgoing(frame)
        },
        afterOutgoing = afterOutgoing,
        onIncoming = onIncoming,
    )

    protected open suspend fun closeResources() {}

    suspend fun close() = withContext(NonCancellable) {
        try {
            closeResources()
        } finally {
            peer.close()
            scope.coroutineContext[Job]!!.cancelAndJoin()
        }
    }
}

internal suspend fun <T : BaseSessionFixture> withFixture(
    fixture: T,
    timeoutMs: Long = 15000,
    block: suspend (T) -> Unit,
) {
    try {
        withTimeout(timeoutMs) { block(fixture) }
    } finally {
        fixture.close()
    }
}

internal fun ByteArray.getIntLE(offset: Int): Int =
    ByteBuffer.wrap(this, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int

internal fun ByteArray.putIntLE(offset: Int, value: Int) {
    ByteBuffer.wrap(this, offset, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(value)
}

internal fun SacpFrame.isCommand(set: Int, id: Int): Boolean =
    commandSet == set && commandId == id

internal fun SacpFrame.isCoordinatesFrame(includeCompletion: Boolean = true): Boolean =
    commandSet == 1 && (commandId == 0x30 || (includeCompletion && commandId == 0x33))

internal fun SacpFrame.isRecoveryInfoReply(): Boolean =
    attribute == 1 && commandSet == 0xac && commandId == 7

internal fun SacpFrame.withPayload(edit: (ByteArray) -> Unit): SacpFrame =
    copy(payload = payload.copyOf().also(edit))

internal fun SacpFrame.withResult(code: Int): SacpFrame =
    copy(payload = byteArrayOf(code.toByte()))

internal fun SacpFrame.withOriginXShift(milliunits: Int): SacpFrame =
    withPayload { it.putIntLE(22, milliunits) }

internal fun SacpFrame.withMachineSerial(serial: Long): SacpFrame =
    withPayload { data -> repeat(4) { data[3 + it] = (serial shr (it * 8)).toByte() } }

internal fun SacpFrame.withModules(transform: (List<ModuleInfo>) -> List<ModuleInfo>): SacpFrame {
    val modules = transform(ReadOnlyCommands.modules().decodeResponse(payload))
    return copy(payload = payload {
        u8(0); u8(modules.size)
        modules.forEach {
            u8(it.key); u16(it.deviceId); u8(it.subIndex); u8(it.status)
            u32(it.serialNumber); u8(it.hardwareVersion); string(it.firmwareVersion)
        }
    })
}

internal fun SimulatedJobController.pulseFault(fault: MachineFault, restrictions: List<Int>) {
    reportFault(FaultNotification.Raised(fault, restrictions))
    reportFault(FaultNotification.Cleared(listOf(fault), emptyList()))
}

internal fun deleteRecursively(path: Path) {
    Files.walk(path).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
}

internal suspend fun rejects(message: String = "Expected rejection", block: suspend () -> Unit) {
    val error = runCatching { block() }.exceptionOrNull()
    if (error is CancellationException || error is AssertionError) throw error
    assertNotNull(message, error)
}
