package dev.snapmaker.reloaded.remote

import dev.snapmaker.reloaded.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlin.math.roundToInt

data class LaserPoint(val x: Double, val y: Double)
data class LaserGeometry(val points: List<LaserPoint>, val corners: List<LaserPoint>)
data class LaserVector(val x: Double, val y: Double, val z: Double)

sealed interface LaserChange {
    data class Capture(val position: LaserVector, val feed: Int, val quality: Int) : LaserChange
    data class Measure(val position: LaserPoint) : LaserChange
    data class Calibrate(val head: Int, val geometry: LaserGeometry) : LaserChange
    data class SetVector(val head: Int, val position: LaserVector) : LaserChange
}

interface RemoteLaserActions {
    suspend fun confirm(client: RemoteClientName, change: LaserChange): Boolean
    suspend fun capture(change: LaserChange.Capture, guard: () -> Unit): ByteArray
    suspend fun measure(change: LaserChange.Measure, guard: () -> Unit): Double
    suspend fun calibrate(change: LaserChange.Calibrate, guard: () -> Unit)
    suspend fun setVector(change: LaserChange.SetVector, guard: () -> Unit)
    suspend fun geometry(head: Int): LaserGeometry
    suspend fun calibrationPhoto(head: Int): ByteArray
    suspend fun vector(head: Int): LaserVector
}

// Luban ToolHeadType is an ordinal for 03/06/07. The test vector commands use module IDs.
private fun PayloadReader.cameraHead() = when (u8()) {
    0 -> 2
    1 -> 14
    else -> throw IllegalArgumentException("Invalid camera type")
}
private fun PayloadReader.vector() = LaserVector(fixed(), fixed(), fixed())
private fun PayloadReader.points() = array { LaserPoint(fixed(), fixed()) }.also { require(it.size == 4) }
private fun PayloadWriter.fixed(value: Double) = i32((value * 1000).roundToInt())
private fun PayloadWriter.points(points: List<LaserPoint>) {
    require(points.size == 4)
    u8(points.size)
    points.forEach { fixed(it.x); fixed(it.y) }
}

/** Per authenticated socket. The file callbacks must remain available while 05/06 waits. */
internal class RemoteLaserSession(private val actions: RemoteLaserActions, private val connection: RemoteTcpConnection) {
    private val photos = linkedMapOf<Int, ByteArray>()
    private val transfer = RemotePhotoTransfer()
    private val busy = Mutex()

    suspend fun handle(id: Int, bytes: ByteArray, client: RemoteClientName, guard: () -> Unit,
        respond: suspend (ByteArray) -> Unit) {
        if (id == 1 || id == 2) {
            transfer.handle(id, bytes, respond)
            return
        }
        if (!busy.tryLock()) return respond(byteArrayOf(13))
        try {
            val result = try {
                guard()
                execute(id, bytes, client, guard)
            } catch (_: IllegalArgumentException) { byteArrayOf(6) }
            catch (_: TimeoutCancellationException) { currentCoroutineContext().ensureActive(); byteArrayOf(202.toByte()) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { byteArrayOf(200.toByte()) }
            respond(result)
        } finally { busy.unlock() }
    }

    private suspend fun execute(id: Int, bytes: ByteArray, client: RemoteClientName, guard: () -> Unit): ByteArray {
        suspend fun approve(change: LaserChange) {
            check(withTimeout(60_000) { actions.confirm(client, change) })
            guard()
        }
        return when (id) {
            3 -> {
                val geometry = actions.geometry(readPayload(bytes) { it.cameraHead() })
                payload { u8(0); points(geometry.points); points(geometry.corners) }
            }
            4 -> {
                val (index, change) = readPayload(bytes) {
                    it.u8() to LaserChange.Capture(it.vector(), it.u16(), it.u8())
                }
                require(change.feed > 0)
                approve(change)
                photos.remove(index)
                val jpeg = actions.capture(change, guard)
                check(jpeg.size in 1..MAX_CACHE)
                guard()
                while (photos.values.sumOf { it.size } + jpeg.size > MAX_CACHE) photos.remove(photos.keys.first())
                photos[index] = jpeg
                byteArrayOf(0)
            }
            5, 6 -> {
                val key = readPayload(bytes) { if (id == 5) it.u8() else it.cameraHead() }
                val jpeg = if (id == 5) checkNotNull(photos[key]) else actions.calibrationPhoto(key)
                val name = if (id == 5) "$key.jpg" else "10WLaserCalibration.jpg"
                transfer.send(connection, name, jpeg, guard)
            }
            7 -> {
                val change = readPayload(bytes) { LaserChange.Calibrate(it.cameraHead(), LaserGeometry(it.points(), it.points())) }
                approve(change)
                actions.calibrate(change, guard)
                byteArrayOf(0)
            }
            9 -> {
                val change = readPayload(bytes) {
                    val position = LaserPoint(it.fixed(), it.fixed())
                    it.u16() // Stock ignores the supplied feed.
                    LaserChange.Measure(position)
                }
                approve(change)
                val height = withTimeout(120_000) {
                    val deadline = currentCoroutineContext()
                    actions.measure(change) { deadline.ensureActive(); guard() }
                }
                if (height !in 0.0..420.0) byteArrayOf(201.toByte()) else payload { u8(0); fixed(height) }
            }
            0x90, 0x91 -> {
                val (head, position) = readPayload(bytes) {
                    check(it.u8() == 4) // GsonHelper's A400 model ID
                    it.u8() to if (id == 0x90) it.vector() else null
                }
                check(head == 2 || head == 14)
                if (position != null) {
                    val change = LaserChange.SetVector(head, position)
                    approve(change)
                    actions.setVector(change, guard)
                    byteArrayOf(0)
                } else {
                    val v = actions.vector(head)
                    payload { u8(0); fixed(v.x); fixed(v.y); fixed(v.z) }
                }
            }
            else -> error("Unsupported laser request")
        }
    }

    companion object {
        val commands = setOf(1, 2, 3, 4, 5, 6, 7, 9, 0x90, 0x91).map { 0xb0 to it }
        private const val MAX_CACHE = 16 * 1024 * 1024
    }
}
