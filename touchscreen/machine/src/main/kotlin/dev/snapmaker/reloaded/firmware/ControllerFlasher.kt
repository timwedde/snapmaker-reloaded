package dev.snapmaker.reloaded.firmware

import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.protocol.ProductInfo
import dev.snapmaker.reloaded.protocol.ReadOnlyCommands
import dev.snapmaker.reloaded.protocol.SacpCodec
import dev.snapmaker.reloaded.protocol.SacpFrame
import dev.snapmaker.reloaded.protocol.SacpStreamDecoder
import java.io.Closeable
import java.io.EOFException
import java.io.RandomAccessFile
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.time.TimeSource

/**
 * Blocking A400 application update on an exclusively owned UART. The caller verifies the signed
 * release or selects a pinned stock image, interlocks the machine and journals before dispatch.
 * Only the application partition can be written. Never retry a start command automatically.
 */
object ControllerFlasher {
    // STM32F407VE board definition: 512 KiB flash, application linked at +64 KiB.
    private const val MAX_BODY = (512 - 64) * 1024
    private val appVersion = Regex("""[Vv]\d+\.\d+\.\d+(-\d+)?""")
    private val bootVersion = Regex("""[Vv]\d+\.\d+\.\d+-boot""")

    fun isBootloader(product: ProductInfo): Boolean =
        product.model == 3 && product.hardwareVersion == 255 && bootVersion.matches(product.firmwareVersion)

    /** Only probe an exclusive port on a known machine. A reply can hold the bootloader at startup. */
    fun probe(transport: ByteTransport): ProductInfo = Link(transport).use { it.identify() }

    class Prepared internal constructor(val image: ControllerImage, val sha256: String,
        internal val chunks: FirmwareChunkSupplier)

    // The full Artisan version differs from the controller version. Only this known-good
    // application payload is trusted without an Artifex release signature.
    private const val STOCK_IMAGE = "a9fbcab68476323716949ed34959a6dee15640e87b4ab30b4d7e9bbfb13b92a0"

    fun stockController(bundle: FirmwareBundle): InspectedPayload? =
        bundle.payloads.singleOrNull { it.entry.kind == PayloadKind.CONTROLLER }?.takeIf {
            bundle.flags == 0L && bundle.version == "Artisan_V2.8.0_20260210" &&
                it.controller?.version == "V2.3.3" && it.sha256 == STOCK_IMAGE
        }

    fun prepareStock(files: FirmwareFiles, path: Path, progress: (Int) -> Unit, checkCancelled: () -> Unit): Prepared {
        val bundle = files.inspect(path, progress, checkCancelled)
        val payload = requireNotNull(stockController(bundle)) { "Unrecognized stock application" }
        return snapshot(path, payload, STOCK_IMAGE)
    }

    fun prepareSigned(path: Path, version: String, sha256: String): Prepared {
        require(Files.size(path) in (48L + 256 + 10)..(48L + 256 + MAX_BODY)) { "Invalid controller bundle size" }
        val outer = FirmwareBundleReader.inspect(path)
        val payload = outer.payloads.singleOrNull()
        require(payload != null && outer.flags == 0L && outer.version.matches(Regex("SM3_${Regex.escape(version)}_[0-9]{8}")) &&
            payload.entry.offset == 48L && payload.entry.length + 48 == outer.length) { "Expected a controller-only SM3 bundle" }
        val image = requireNotNull(payload.controller) { "Missing A400 application image" }
        require(image.version == version && payload.sha256 == sha256) { "Controller image differs from signed manifest" }

        return snapshot(path, payload, sha256)
    }

    private fun snapshot(path: Path, payload: InspectedPayload, sha256: String): Prepared {
        val image = requireNotNull(payload.controller)
        require(image.bodyLength in 10L..MAX_BODY.toLong())
        // Do not reopen a mutable file for each chunk after the controller has erased its application.
        val bytes = ByteArray(payload.entry.length.toInt())
        RandomAccessFile(path.toFile(), "r").use { file ->
            file.seek(payload.entry.offset)
            file.readFully(bytes)
        }
        require(MessageDigest.getInstance("SHA-256").digest(bytes).toHexString() == sha256) {
            "Controller image changed during inspection"
        }
        val vectors = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val stack = vectors.getInt(256)
        val reset = vectors.getInt(260)
        require(stack in 0x20000004..0x20020000 && stack % 4 == 0 &&
            reset and 1 == 1 && reset.toLong() in image.runAddress + 8 until image.runAddress + image.bodyLength) {
            "Invalid A400 application vectors"
        }
        return Prepared(image, sha256, FirmwareChunkSupplier(bytes, payload))
    }

    /** A successful return still requires reconnecting and verifying the running application version. */
    fun flash(transport: ByteTransport, prepared: Prepared, expected: ProductInfo,
        clock: TimeSource = TimeSource.Monotonic, onProgress: (Int) -> Unit = {}) {
        Link(transport, clock).use { link ->
            val product = link.identify()
            check(product.serialNumber in 1L..0xfffffffeL && product == expected) {
                "Controller identity, version or mode changed. Reconnect before updating."
            }
            onProgress(0)
            link.transfer(prepared.image.bodyLength, prepared.chunks, onProgress)
        }
        onProgress(100)
    }

    private class Link(private val port: ByteTransport, private val clock: TimeSource = TimeSource.Monotonic) : Closeable {
        private val decoder = SacpStreamDecoder()
        private val incoming = ArrayDeque<SacpFrame>()
        private val buffer = ByteArray(2048)
        // The bootloader truncates request sequences to uint8 when building ACKs.
        private val sequence = Random.nextInt(1, 255)
        private val watchdog = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
        override fun close() { watchdog.shutdownNow() }

        /** Native writes as well as reads may block. Closing the exclusive transport wakes both. */
        private fun <T> bounded(seconds: Long, operation: () -> T): T {
            val timeout = watchdog.schedule({ port.close() }, seconds, TimeUnit.SECONDS)
            try {
                return operation()
            } finally {
                timeout.cancel(false)
            }
        }

        fun identify(): ProductInfo = bounded(5) {
            val query = ReadOnlyCommands.productInfo()
            port.write(SacpCodec.encode(SacpFrame(1, 2, 0, sequence, query.commandSet, query.commandId, query.payload)))
            val reply = next(4000) { it.attribute == 1 && it.sequence == sequence &&
                it.commandSet == query.commandSet && it.commandId == query.commandId }
            val product = query.decodeResponse(reply.payload)
            check(product.model == 3 && (isBootloader(product) || appVersion.matches(product.firmwareVersion))) {
                "Unrecognized Artisan controller"
            }
            product
        }

        private fun next(timeoutMs: Long, accept: (SacpFrame) -> Boolean): SacpFrame =
            poll(timeoutMs, accept) ?: throw SocketTimeoutException("Controller update timed out")

        private fun poll(timeoutMs: Long, accept: (SacpFrame) -> Boolean): SacpFrame? {
            val start = clock.markNow()
            while (start.elapsedNow().inWholeMilliseconds < timeoutMs) {
                if (incoming.isEmpty()) {
                    val count = bounded(5) { port.read(buffer) }
                    if (count < 0) throw EOFException("Controller disconnected during update")
                    incoming.addAll(decoder.feed(buffer, 0, count))
                }
                while (incoming.isNotEmpty()) {
                    val frame = incoming.removeFirst()
                    if (frame.receiverId == 2 && frame.senderId == 1 && accept(frame)) return frame
                }
            }
            return null
        }

        private fun send(message: FirmwareUpdatePayload) {
            // Boot protocol has a 2048-byte frame buffer. Normal application traffic stays at 1024.
            val frame = SacpFrame(1, 2, message.attribute, message.sequence, message.commandSet, message.commandId, message.payload)
            bounded(5) { port.write(SacpCodec.encode(frame, maxFrameSize = 2048)) }
        }

        fun transfer(length: Long, chunks: FirmwareChunkSupplier, progress: (Int) -> Unit) = bounded(300) {
            val start = chunks.startRequest(sequence + 1)
            send(start)
            val ack = next(15000) { it.commandSet == 0xad && (it.commandId == 0x10 ||
                it.attribute == 1 && it.commandId == 1 && it.sequence == start.sequence) }
            check(ack.commandId == 1 && ack.payload.contentEquals(byteArrayOf(0))) {
                "Controller rejected update start (code ${ack.payload.firstOrNull()})"
            }
            var frontier = 0L
            var previous = 0L
            var percent = 0
            while (true) {
                val frame = next(if (frontier == 0L) 20000 else 12000) {
                    it.commandSet == 0xad && it.attribute == 0 && it.commandId in setOf(2, 3, 0x10)
                }
                when (frame.commandId) {
                    2 -> {
                        val request = FirmwareTransfer.decodeChunkRequest(frame.sequence, frame.payload)
                        // A request confirms the preceding bytes. Retries and partial writes can
                        // repeat an offset, but can never skip bytes or rewind confirmed storage.
                        require(request.index in previous..frontier && request.index < length && request.maxSpace in 1..2000) {
                            "Invalid controller update offset or capacity"
                        }
                        val response = chunks.chunkResponse(request)
                        send(response)
                        previous = request.index
                        frontier = request.index + response.payload.size - 7
                        val confirmed = (100 * previous / length).toInt()
                        if (confirmed > percent) { percent = confirmed; progress(percent) }
                    }
                    3 -> {
                        val result = FirmwareTransfer.decodeFinishResult(frame.payload)
                        check(result != 0 || frontier == length) { "Premature controller update completion" }
                        send(FirmwareTransfer.finishAcknowledgement(frame.sequence))
                        check(result == 0) { "Controller firmware verification failed (code $result)" }
                        // A lost ACK causes a fresh END request after 1s. Do not query the
                        // controller during the bootloader's final verification and jump.
                        val started = clock.markNow()
                        while (true) {
                            val remaining = 2000L - started.elapsedNow().inWholeMilliseconds
                            val retry = poll(remaining) { it.commandSet == 0xad && it.attribute == 0 } ?: break
                            check(retry.commandId == 3 && FirmwareTransfer.decodeFinishResult(retry.payload) == 0) {
                                "Controller did not complete update"
                            }
                            send(FirmwareTransfer.finishAcknowledgement(retry.sequence))
                        }
                        break
                    }
                    else -> error("Controller update failed (code ${frame.payload.firstOrNull()})")
                }
            }
        }
    }
}
