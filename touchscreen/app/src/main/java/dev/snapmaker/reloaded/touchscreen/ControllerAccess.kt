package dev.snapmaker.reloaded.touchscreen

import dev.snapmaker.reloaded.machine.ByteTransport
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.Closeable

/** One controller owner per application process. This does not exclude the separate stock app. */
class ControllerAccess {
    private var owner: Any? = null
    private val mutableAvailable = MutableStateFlow(true)
    val available = mutableAvailable.asStateFlow()

    fun acquire(): Closeable = synchronized(this) {
        check(owner == null) { "Controller is already in use; close the current connection or workflow first" }
        val token = Any()
        owner = token
        mutableAvailable.value = false
        Closeable {
            synchronized(this) {
                if (owner === token) { owner = null; mutableAvailable.value = true }
            }
        }
    }

    fun open(factory: () -> ByteTransport): ByteTransport {
        val lease = acquire()
        try {
            val transport = factory()
            return object : ByteTransport {
                private var closed = false
                override fun read(buffer: ByteArray) = transport.read(buffer)
                override fun write(bytes: ByteArray) = transport.write(bytes)
                @Synchronized override fun close() {
                    if (!closed) {
                        // Failed close must not grant another owner access to a possibly open port.
                        transport.close()
                        closed = true
                        lease.close()
                    }
                }
            }
        } catch (failure: Throwable) {
            lease.close()
            throw failure
        }
    }
}
