package dev.snapmaker.reloaded.touchscreen

import dev.snapmaker.reloaded.machine.ByteTransport
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ControllerAccessTest {
    @Test fun concurrentClaimsHaveOneWinnerAndOldReleaseCannotReleaseTheNewOwner() {
        val access = ControllerAccess()
        val start = CountDownLatch(1)
        val arrived = CountDownLatch(2)
        val finish = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val attempts = List(2) { executor.submit<Boolean> {
                start.await()
                val lease = runCatching { access.acquire() }.getOrNull()
                arrived.countDown()
                finish.await()
                lease?.close()
                lease != null
            } }
            start.countDown()
            assertTrue(arrived.await(5, TimeUnit.SECONDS))
            assertFalse(access.available.value)
            finish.countDown()
            assertEquals(1, attempts.count { it.get(5, TimeUnit.SECONDS) })
            val old = access.acquire()
            old.close()
            val current = access.acquire()
            old.close()
            assertFalse(access.available.value)
            current.close()
            assertTrue(access.available.value)
        } finally { finish.countDown(); executor.shutdownNow() }
    }

    @Test fun failedOpenReleasesAdmissionButFailedCloseRetainsItUntilSuccessfulClosure() {
        val access = ControllerAccess()
        assertThrows(IOException::class.java) { access.open { throw IOException("open failed") } }
        assertTrue(access.available.value)
        var rejectClose = true
        val transport = access.open { object : ByteTransport {
            override fun read(buffer: ByteArray) = -1
            override fun write(bytes: ByteArray) = Unit
            override fun close() { if (rejectClose) throw IOException("close failed") }
        } }
        assertThrows(IllegalStateException::class.java) { access.open { error("Second factory must not run") } }
        assertThrows(IOException::class.java) { transport.close() }
        assertFalse(access.available.value)
        rejectClose = false
        transport.close()
        val current = access.acquire()
        transport.close()
        assertFalse(access.available.value)
        current.close()
    }
}
