package dev.snapmaker.reloaded.remote

import org.junit.Assert.*
import org.junit.Test

class RemoteAuthorizationTest {
    private class Trust : RemoteTrustStore {
        val tokens = mutableSetOf<String>()
        var failWrite = false
        override fun contains(token: String) = token in tokens
        override fun remember(token: String) { check(!failWrite); tokens.add(token) }
    }
    private fun hello(token: String) = RemoteWire.hello(RemoteHello("workstation", "Luban", token))
    private fun approval(value: RemoteAdmission) = (value as RemoteAdmission.ApprovalRequired).approval

    @Test fun rememberedClientsSkipOnlyTheOptionalVerificationAndEmptyTokensNeverBecomeTrusted() {
        val trust = Trust()
        val access = RemoteAuthorization(trust)
        for (token in listOf("client-token", "")) {
            val connection = Any()
            val request = approval(access.begin(connection, hello(token)))
            assertFalse(access.isAuthorized(connection))
            assertEquals(0, access.decide(request, true).result)
            assertTrue(access.isAuthorized(connection))
            access.disconnected(connection)
            val next = Any()
            val decision = access.begin(next, hello(token))
            if (token.isEmpty()) assertTrue(decision is RemoteAdmission.ApprovalRequired)
            else assertArrayEquals(RemoteWire.helloReply(0), (decision as RemoteAdmission.Reply).payload())
            access.disconnected(next)
        }
        assertEquals(setOf("client-token"), trust.tokens)
        access.configure(true, RemoteVerification.EVERY_CONNECTION)
        val connection = Any()
        val request = approval(access.begin(connection, hello("client-token")))
        assertEquals(200, access.decide(request, false).result)
        assertFalse(access.isAuthorized(connection))
    }

    @Test fun competingOrStaleClientsCannotStealOrReleaseTheReservedSlot() {
        val access = RemoteAuthorization(Trust())
        val first = Any()
        val second = Any()
        val stale = approval(access.begin(first, hello("first")))
        assertSame(RemoteAdmission.Busy, access.begin(second, hello("second")))
        access.disconnected(second)
        assertSame(RemoteAdmission.Busy, access.begin(second, hello("second")))
        access.disconnected(first)
        val current = approval(access.begin(second, hello("second")))
        assertEquals(200, access.decide(stale, true).result)
        assertFalse(access.isAuthorized(second))
        assertEquals(0, access.decide(current, true).result)
        access.disconnected(first)
        assertTrue(access.isAuthorized(second))
        assertEquals(200, access.decide(current, false).result)
        assertTrue(access.isAuthorized(second))
    }

    @Test fun disablingAdmissionKeepsTheAuthenticatedClientUntilDisconnect() {
        val access = RemoteAuthorization(Trust())
        val connection = Any()
        val request = approval(access.begin(connection, hello("first")))
        assertEquals(0, access.decide(request, true).result)
        access.configure(false, RemoteVerification.EVERY_CONNECTION)
        assertTrue(access.isAuthorized(connection))
        access.disconnected(connection)
        assertEquals(201, (access.begin(Any(), hello("second")) as RemoteAdmission.Reply).result)
    }

    @Test fun malformedDisabledAndFailedPersistenceNeverAuthorizeOrKeepAStaleApproval() {
        val trust = Trust()
        val access = RemoteAuthorization(trust)
        val connection = Any()
        assertEquals(6, (access.begin(connection, byteArrayOf(1)) as RemoteAdmission.Reply).result)
        val stale = approval(access.begin(connection, hello("first")))
        access.configure(false, RemoteVerification.REMEMBER_CLIENTS)
        assertEquals(0, access.decide(stale, true).result)
        access.disconnected(connection)
        assertEquals(201, (access.begin(Any(), hello("first")) as RemoteAdmission.Reply).result)
        access.configure(true, RemoteVerification.REMEMBER_CLIENTS)
        val current = approval(access.begin(connection, hello("untrusted")))
        trust.failWrite = true
        assertThrows(IllegalStateException::class.java) { access.decide(current, true) }
        assertFalse(access.isAuthorized(connection))
        assertEquals(200, access.decide(current, true).result)
        assertTrue(access.begin(Any(), hello("another")) is RemoteAdmission.ApprovalRequired)
    }
}
