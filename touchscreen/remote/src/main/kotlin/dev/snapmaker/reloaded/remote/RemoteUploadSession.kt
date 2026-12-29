package dev.snapmaker.reloaded.remote

import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex

/** One upload owner per authenticated connection. No sockets, retries or machine commands.
 * The caller sends b0:02 success only after receive returns, and owns transport cancellation.
 */
class RemoteUploadSession(private val authorization: RemoteAuthorization, private val connection: Any) {
    private val upload = Mutex()

    /** pull must call checkActive immediately before dispatch, including after waiting for its writer.
     * publish consumes/imports the verified file before cleanup, using checkActive during long copies.
     * It owns its destination transaction; cleanup here removes only this transfer's private files.
     */
    suspend fun receive(descriptor: RemoteFile, directory: Path,
        pull: suspend (index: Int, checkActive: () -> Unit) -> RemoteChunkReply,
        publish: (VerifiedRemoteFile, checkActive: () -> Unit) -> Unit) = withContext(Dispatchers.IO) {
        check(upload.tryLock()) { "A file transfer is already active on this connection" }
        try {
            check(authorization.isAuthorized(connection)) { "Remote connection is not authorized" }
            RemoteFileReceiver.create(descriptor, directory).use { receiver ->
                coroutineScope {
                    val transfer = currentCoroutineContext()
                    val checkActive = {
                        transfer.ensureActive()
                        check(authorization.isAuthorized(connection)) { "Remote authorization was revoked" }
                    }
                    val next = AtomicInteger()
                    // RemoteFileController starts ten requests and replenishes one per received chunk.
                    List(minOf(10, descriptor.packages)) {
                        launch {
                            while (true) {
                                checkActive()
                                val index = next.getAndIncrement()
                                if (index >= descriptor.packages) break
                                val response = pull(index, checkActive)
                                checkActive()
                                check(response.result == 0) { "Remote client rejected package $index (${response.result})" }
                                val chunk = checkNotNull(response.chunk) { "Missing remote package" }
                                check(chunk.index == index) { "Remote package does not match its request" }
                                receiver.accept(chunk)
                            }
                        }
                    }.joinAll()
                    checkActive()
                    val verified = receiver.finish(checkActive)
                    checkActive()
                    publish(verified, checkActive)
                }
            }
        } finally { upload.unlock() }
    }
}
