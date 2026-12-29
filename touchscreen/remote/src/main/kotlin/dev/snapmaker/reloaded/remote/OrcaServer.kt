package dev.snapmaker.reloaded.remote

import io.ktor.http.*
import io.ktor.http.cio.*
import io.ktor.server.application.*
import io.ktor.server.cio.CIO
import io.ktor.server.engine.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.utils.io.*
import io.ktor.utils.io.jvm.javaio.*
import kotlinx.io.readString
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex

private const val VERSION = """{"api":"0.1","server":"1.2.3","text":"OctoPrint 1.2.3/Screen Dummy","machineConnection":true}"""
private const val MAX_UPLOAD = 512L * 1024 * 1024

/** The three stock Orca routes. Never expose the legacy Luban command API. */
suspend fun serveOrca(bind: InetSocketAddress, staging: Path, enabled: () -> Boolean,
    devicePage: () -> String, onBound: (Int) -> Unit,
    upload: suspend (String, Path, Boolean) -> Unit): Unit = withContext(Dispatchers.IO) {
    val transfer = Mutex()
    val server = embeddedServer(CIO, host = bind.hostString, port = bind.port) {
        routing {
            get("/") {
                if (enabled()) call.respondText(devicePage(), ContentType.Text.Html)
                else call.respond(HttpStatusCode.Forbidden)
            }
            get("/api/version") {
                if (enabled()) call.respondText(VERSION, ContentType.Application.Json)
                else call.respond(HttpStatusCode.Forbidden)
            }
            post("/api/files/local") {
                if (!enabled()) return@post call.respond(HttpStatusCode.Forbidden)
                if (!transfer.tryLock()) return@post call.respond(HttpStatusCode.ServiceUnavailable)
                // A client may submit its next upload as soon as it sees the response.
                val status = try {
                    val size = call.request.contentLength()
                    when {
                        size == null -> HttpStatusCode.LengthRequired
                        size > MAX_UPLOAD -> HttpStatusCode.PayloadTooLarge
                        else -> {
                            require(call.request.contentType().match(ContentType.MultiPart.FormData))
                            val file = Files.createDirectories(staging).resolve("orca.part")
                            try {
                                val (name, print) = withTimeout(600_000) { call.receiveOrcaFile(file, size) }
                                upload(name, file, print)
                                HttpStatusCode.OK
                            } finally { Files.deleteIfExists(file) }
                        }
                    }
                } catch (failure: kotlinx.coroutines.CancellationException) {
                    currentCoroutineContext().ensureActive()
                    HttpStatusCode.RequestTimeout
                } catch (_: IllegalArgumentException) {
                    HttpStatusCode.BadRequest
                } catch (_: IllegalStateException) {
                    HttpStatusCode.ServiceUnavailable
                } finally { transfer.unlock() }
                when (status) {
                    HttpStatusCode.OK -> call.respondText("Upload successfully.")
                    HttpStatusCode.BadRequest -> call.respondText("Invalid Orca upload", status = status)
                    HttpStatusCode.ServiceUnavailable -> call.respondText("Machine is not ready", status = status)
                    else -> call.respond(status)
                }
            }
        }
    }
    try {
        server.startSuspend()
        onBound(server.engine.resolvedConnectors().single().port)
        awaitCancellation()
    } finally { withContext(NonCancellable) { server.stopSuspend(0, 1000) } }
}

// Orca can send the print flag after the file. Stream to private storage and bound non-file fields.
private suspend fun ApplicationCall.receiveOrcaFile(file: Path, size: Long) = coroutineScope {
    var name: String? = null
    var print: Boolean? = null
    val parts = parseMultipart(receiveChannel(), request.headers[HttpHeaders.ContentType]!!, size, MAX_UPLOAD)
    for (part in parts) try {
        if (part !is MultipartEvent.MultipartPart) continue
        val disposition = ContentDisposition.parse(requireNotNull(part.headers.await()[HttpHeaders.ContentDisposition]).toString())
        when (disposition.parameter("name")) {
            "file" -> {
                require(name == null)
                name = requireNotNull(disposition.parameter("filename")).also {
                    require(it.isNotBlank() && it.none { c -> c == '/' || c == '\\' || c.isISOControl() })
                }
                Files.newOutputStream(file).buffered().use { require(part.body.copyTo(it) > 0) }
            }
            "print" -> {
                require(print == null)
                print = part.body.readBuffer(6).readString().toBooleanStrict()
            }
        }
    } finally { part.releaseSuspend() }
    requireNotNull(name) to requireNotNull(print)
}
