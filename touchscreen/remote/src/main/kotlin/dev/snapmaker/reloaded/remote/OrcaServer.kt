package dev.snapmaker.reloaded.remote

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex

private const val VERSION = """{"api":"0.1","server":"1.2.3","text":"OctoPrint 1.2.3/Screen Dummy","machineConnection":true}"""
private const val MAX_UPLOAD = 512L * 1024 * 1024
private const val MAX_HEADER_BYTES = 16 * 1024

/** The three stock Orca routes. Never expose the legacy Luban command API. */
suspend fun serveOrca(bind: InetSocketAddress, staging: Path, enabled: () -> Boolean,
    devicePage: () -> String, onBound: (Int) -> Unit,
    upload: suspend (String, Path, Boolean) -> Unit): Unit = withContext(Dispatchers.IO) {
    val transfer = Mutex()
    val server = ServerSocket().apply { reuseAddress = true; bind(bind) }
    val closer = launch(Dispatchers.Default) {
        try { awaitCancellation() } finally { try { server.close() } catch (_: IOException) {} }
    }
    try {
        onBound(server.localPort)
        coroutineScope {
            while (isActive) {
                val socket = try { server.accept() } catch (e: IOException) {
                    if (!isActive || server.isClosed) break else throw e
                }
                launch(Dispatchers.IO) {
                    handleClient(socket, transfer, staging, enabled, devicePage, upload)
                }
            }
        }
    } finally {
        closer.cancel()
        try { server.close() } catch (_: IOException) {}
    }
}

private suspend fun handleClient(socket: Socket, transfer: Mutex, staging: Path,
    enabled: () -> Boolean, devicePage: () -> String, upload: suspend (String, Path, Boolean) -> Unit) {
    socket.use { s ->
        s.soTimeout = 30_000
        val input = BufferedInputStream(s.getInputStream(), 16 * 1024)
        val output = BufferedOutputStream(s.getOutputStream(), 8 * 1024)
        val request = try { readHttpHead(input) } catch (_: IOException) { return } ?: return
        val path = request.target.substringBefore('?')
        when {
            request.method == "GET" && path == "/" -> {
                if (enabled()) writeResponse(output, 200, "OK", "text/html; charset=utf-8", devicePage())
                else writeResponse(output, 403, "Forbidden")
            }
            request.method == "GET" && path == "/api/version" -> {
                if (enabled()) writeResponse(output, 200, "OK", "application/json; charset=utf-8", VERSION)
                else writeResponse(output, 403, "Forbidden")
            }
            request.method == "POST" && path == "/api/files/local" -> {
                if (!enabled()) { writeResponse(output, 403, "Forbidden"); return }
                if (!transfer.tryLock()) { writeResponse(output, 503, "Service Unavailable", "text/plain; charset=utf-8", "Machine is not ready"); return }
                // A client may submit its next upload as soon as it sees the response.
                val status = try {
                    val size = request.headers["content-length"]?.toLongOrNull()
                    when {
                        size == null || size < 0 -> 411
                        size > MAX_UPLOAD -> 413
                        else -> {
                            val boundary = parseMultipartBoundary(request.headers["content-type"])
                                ?: throw IllegalArgumentException("Missing multipart boundary")
                            if (request.headers["expect"]?.equals("100-continue", ignoreCase = true) == true) {
                                output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                                output.flush()
                            }
                            s.soTimeout = 600_000
                            val file = Files.createDirectories(staging).resolve("orca.part")
                            try {
                                val (name, print) = withTimeout(600_000) {
                                    receiveOrcaFile(BoundedInputStream(input, size), boundary, file)
                                }
                                upload(name, file, print)
                                200
                            } finally { Files.deleteIfExists(file) }
                        }
                    }
                } catch (_: TimeoutCancellationException) {
                    408
                } catch (_: SocketTimeoutException) {
                    408
                } catch (failure: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    408
                } catch (_: IllegalArgumentException) {
                    400
                } catch (_: IllegalStateException) {
                    503
                } catch (_: IOException) {
                    return
                } finally { transfer.unlock() }
                when (status) {
                    200 -> writeResponse(output, 200, "OK", "text/plain; charset=utf-8", "Upload successfully.")
                    400 -> writeResponse(output, 400, "Bad Request", "text/plain; charset=utf-8", "Invalid Orca upload")
                    408 -> writeResponse(output, 408, "Request Timeout")
                    411 -> writeResponse(output, 411, "Length Required")
                    413 -> writeResponse(output, 413, "Payload Too Large")
                    503 -> writeResponse(output, 503, "Service Unavailable", "text/plain; charset=utf-8", "Machine is not ready")
                    else -> writeResponse(output, status, "Error")
                }
            }
            else -> writeResponse(output, 404, "Not Found")
        }
    }
}

private data class HttpHead(val method: String, val target: String, val headers: Map<String, String>)

private fun readHttpHead(input: InputStream): HttpHead? {
    val firstLine = readLineCrlf(input, MAX_HEADER_BYTES) ?: return null
    val parts = firstLine.split(' ')
    if (parts.size < 2) throw IllegalArgumentException("Bad request line")
    val headers = LinkedHashMap<String, String>()
    var total = firstLine.length
    while (true) {
        val line = readLineCrlf(input, MAX_HEADER_BYTES - total) ?: throw EOFException()
        total += line.length + 2
        if (line.isEmpty()) break
        val colon = line.indexOf(':')
        if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
    }
    return HttpHead(parts[0], parts[1], headers)
}

private fun readLineCrlf(input: InputStream, limit: Int): String? {
    val out = ByteArrayOutputStream(128)
    var prev = -1
    while (true) {
        val b = input.read()
        if (b < 0) return if (out.size() == 0) null else out.toString(Charsets.ISO_8859_1)
        if (b == '\n'.code) {
            val bytes = out.toByteArray()
            val len = if (prev == '\r'.code && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
            return String(bytes, 0, len, Charsets.ISO_8859_1)
        }
        if (out.size() >= limit) throw IllegalArgumentException("Header too large")
        out.write(b)
        prev = b
    }
}

private fun writeResponse(output: OutputStream, code: Int, reason: String,
    contentType: String? = null, body: String = "") {
    val payload = body.toByteArray(Charsets.UTF_8)
    val sb = StringBuilder(128)
    sb.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
    if (contentType != null) sb.append("Content-Type: ").append(contentType).append("\r\n")
    sb.append("Content-Length: ").append(payload.size).append("\r\n")
    sb.append("Connection: close\r\n\r\n")
    try {
        output.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        if (payload.isNotEmpty()) output.write(payload)
        output.flush()
    } catch (_: IOException) {}
}

private fun parseMultipartBoundary(contentType: String?): String? {
    if (contentType == null) return null
    val segments = contentType.split(';')
    if (!segments[0].trim().equals("multipart/form-data", ignoreCase = true)) return null
    for (i in 1 until segments.size) {
        val eq = segments[i].indexOf('=')
        if (eq > 0 && segments[i].substring(0, eq).trim().equals("boundary", ignoreCase = true)) {
            val raw = segments[i].substring(eq + 1).trim().removeSurrounding("\"")
            if (raw.isNotEmpty()) return raw
        }
    }
    return null
}

private fun parseDispositionParam(header: String, key: String): String? {
    for (segment in header.split(';')) {
        val eq = segment.indexOf('=')
        if (eq > 0 && segment.substring(0, eq).trim().equals(key, ignoreCase = true)) {
            return segment.substring(eq + 1).trim().removeSurrounding("\"")
        }
    }
    return null
}

// Orca can send the print flag after the file. Stream to private storage and bound non-file fields.
private fun receiveOrcaFile(input: InputStream, boundary: String, file: Path): Pair<String, Boolean> {
    val delimiter = "\r\n--$boundary".toByteArray(Charsets.ISO_8859_1)
    val firstDelimiter = "--$boundary".toByteArray(Charsets.ISO_8859_1)
    val reader = MultipartReader(input, delimiter)
    require(reader.consumeOpening(firstDelimiter)) { "Missing opening boundary" }
    var name: String? = null
    var print: Boolean? = null
    while (true) {
        val headers = reader.readPartHeaders()
        val disposition = requireNotNull(headers["content-disposition"]) { "Missing Content-Disposition" }
        when (parseDispositionParam(disposition, "name")) {
            "file" -> {
                require(name == null)
                name = requireNotNull(parseDispositionParam(disposition, "filename")).also {
                    require(it.isNotBlank() && it.none { c -> c == '/' || c == '\\' || c.isISOControl() })
                }
                val written = Files.newOutputStream(file).buffered().use { reader.copyPartTo(it) }
                require(written > 0)
            }
            "print" -> {
                require(print == null)
                val out = ByteArrayOutputStream(8)
                val written = reader.copyPartTo(out, limit = 6)
                require(written in 4..5)
                print = out.toString(Charsets.UTF_8).toBooleanStrict()
            }
            else -> reader.copyPartTo(OutputStream.nullOutputStream())
        }
        if (reader.isClosingBoundary()) break
    }
    return requireNotNull(name) to requireNotNull(print)
}

private class BoundedInputStream(private val delegate: InputStream, private var remaining: Long) : InputStream() {
    override fun read(): Int {
        if (remaining <= 0) return -1
        val b = delegate.read()
        if (b >= 0) remaining--
        return b
    }
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (remaining <= 0) return -1
        val n = delegate.read(b, off, minOf(len.toLong(), remaining).toInt())
        if (n > 0) remaining -= n
        return n
    }
}

private class MultipartReader(private val input: InputStream, private val delimiter: ByteArray) {
    private val buf = ByteArray(maxOf(16 * 1024, delimiter.size * 4))
    private var start = 0
    private var end = 0
    private var eof = false

    private fun fill(): Boolean {
        if (eof) return false
        if (start > 0) {
            val len = end - start
            if (len > 0) System.arraycopy(buf, start, buf, 0, len)
            start = 0
            end = len
        }
        val n = input.read(buf, end, buf.size - end)
        if (n < 0) { eof = true; return false }
        end += n
        return true
    }

    private fun ensure(count: Int): Boolean {
        while (end - start < count) { if (!fill()) return false }
        return true
    }

    fun consumeOpening(firstDelimiter: ByteArray): Boolean {
        while (true) {
            val idx = indexOf(firstDelimiter)
            if (idx >= 0) {
                start = idx + firstDelimiter.size
                if (!ensure(2)) return false
                if (buf[start] == '-'.code.toByte() && buf[start + 1] == '-'.code.toByte()) return false
                require(buf[start] == '\r'.code.toByte() && buf[start + 1] == '\n'.code.toByte())
                start += 2
                return true
            }
            val keep = firstDelimiter.size - 1
            if (end - start > keep) start = end - keep
            if (!fill()) return false
        }
    }

    fun readPartHeaders(): Map<String, String> {
        val headers = LinkedHashMap<String, String>()
        var total = 0
        while (true) {
            val line = readHeaderLine(MAX_HEADER_BYTES - total)
            total += line.length + 2
            if (line.isEmpty()) return headers
            val colon = line.indexOf(':')
            if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
        }
    }

    private fun readHeaderLine(limit: Int): String {
        val out = ByteArrayOutputStream(128)
        while (true) {
            if (!ensure(1)) throw IllegalArgumentException("Truncated part headers")
            val b = buf[start++].toInt() and 0xFF
            if (b == '\n'.code) {
                val bytes = out.toByteArray()
                val len = if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) bytes.size - 1 else bytes.size
                return String(bytes, 0, len, Charsets.ISO_8859_1)
            }
            if (out.size() >= limit) throw IllegalArgumentException("Part headers too large")
            out.write(b)
        }
    }

    fun copyPartTo(output: OutputStream, limit: Long = Long.MAX_VALUE): Long {
        var written = 0L
        while (true) {
            val idx = indexOf(delimiter)
            if (idx >= 0) {
                val count = idx - start
                if (count > 0) {
                    written += count
                    require(written <= limit) { "Part exceeds limit" }
                    output.write(buf, start, count)
                }
                start = idx + delimiter.size
                return written
            }
            val safe = (end - start) - (delimiter.size - 1)
            if (safe > 0) {
                written += safe
                require(written <= limit) { "Part exceeds limit" }
                output.write(buf, start, safe)
                start += safe
            }
            if (!fill()) throw IllegalArgumentException("Unterminated multipart part")
        }
    }

    fun isClosingBoundary(): Boolean {
        if (!ensure(2)) throw IllegalArgumentException("Truncated boundary")
        val a = buf[start]
        val b = buf[start + 1]
        start += 2
        if (a == '-'.code.toByte() && b == '-'.code.toByte()) return true
        require(a == '\r'.code.toByte() && b == '\n'.code.toByte()) { "Invalid boundary suffix" }
        return false
    }

    private fun indexOf(needle: ByteArray): Int {
        val last = end - needle.size
        var i = start
        val first = needle[0]
        outer@ while (i <= last) {
            if (buf[i] == first) {
                for (j in 1 until needle.size) {
                    if (buf[i + j] != needle[j]) { i++; continue@outer }
                }
                return i
            }
            i++
        }
        return -1
    }
}
