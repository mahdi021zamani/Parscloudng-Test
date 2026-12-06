package com.v2ray.ang.service.lantern

import java.io.EOFException
import java.io.FileDescriptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LanternTunHandoffLoopTest {
    private val validOpen = """OPEN {"inet4_address":["10.0.0.1/32"]}""" + "\n"

    @Test
    fun persistentLoopReplacesTunOnlyAfterSuccessfulDescriptorTransfer() {
        val firstTun = FakeTun(41)
        val secondTun = FakeTun(42)
        val factoryResults = ArrayDeque(listOf(firstTun, secondTun))
        val connection = ScriptedConnection(mutableListOf(validOpen, validOpen))
        val owner = LanternTunHandleOwner()
        val handler = LanternTunHandoffHandler(LanternTunFactory { factoryResults.removeFirst() })

        LanternTunHandoffLoop(handler, connection, owner, { true }).run()

        assertTrue(firstTun.closed)
        assertFalse(secondTun.closed)
        assertTrue(owner.hasHandle())
        assertEquals(listOf("OK 41\n", "OK 42\n"), connection.fdReplies)

        owner.close()
        assertTrue(secondTun.closed)
        assertFalse(owner.hasHandle())
    }

    @Test
    fun invalidOpenIsRejectedAndLoopStopsBecauseSidecarRelayClosesOnError() {
        var factoryCalls = 0
        val tun = FakeTun(43)
        val connection = ScriptedConnection(mutableListOf("OPEN invalid-json\\n", validOpen))
        val owner = LanternTunHandleOwner()
        val rejected = mutableListOf<String>()
        val handler = LanternTunHandoffHandler(
            LanternTunFactory {
                factoryCalls++
                tun
            }
        )

        LanternTunHandoffLoop(
            handler = handler,
            connection = connection,
            tunOwner = owner,
            isCurrentGeneration = { true },
            onRejected = { rejected += it.code },
        ).run()

        // The pinned Go relay terminates this connection after any ERR reply.
        assertEquals(listOf("INVALID_TUN_OPTIONS"), rejected)
        assertEquals(listOf("ERR INVALID_TUN_OPTIONS\\n"), connection.textReplies)
        assertTrue(connection.fdReplies.isEmpty())
        assertEquals(0, factoryCalls)
        assertFalse(owner.hasHandle())
        assertTrue(connection.readFailure == null)
        owner.close()
    }

    @Test
    fun activeTunRemainsOwnedWhenHandoffStreamEnds() {
        val tun = FakeTun(44)
        val connection = ScriptedConnection(mutableListOf(validOpen))
        val owner = LanternTunHandleOwner()
        val handler = LanternTunHandoffHandler(LanternTunFactory { tun })

        LanternTunHandoffLoop(handler, connection, owner, { true }).run()

        assertNotNull(connection.readFailure)
        assertFalse(tun.closed)
        assertTrue(owner.hasHandle())
        owner.close()
        assertTrue(tun.closed)
    }

    @Test
    fun ownerRetriesTunCloseFailureWithoutLosingDescriptorReference() {
        val tun = FakeTun(45).apply { failFirstClose = true }
        val owner = LanternTunHandleOwner()
        owner.replace(tun)

        val first = runCatching { owner.close() }
        assertTrue(first.isFailure)
        assertTrue(owner.hasHandle())

        owner.close()
        assertFalse(owner.hasHandle())
        assertEquals(2, tun.closeCount)
    }


    @Test
    fun lateTransferredTunIsClosedAndRetainedForRetryAfterOwnerShutdown() {
        val owner = LanternTunHandleOwner()
        owner.close()
        val lateTun = FakeTun(46).apply { failFirstClose = true }

        val firstCloseFailure = owner.replace(lateTun)
        assertNotNull(firstCloseFailure)
        assertFalse(lateTun.closed)

        owner.close()
        assertTrue(lateTun.closed)
        assertEquals(2, lateTun.closeCount)
        assertFalse(owner.hasHandle())
    }

    @Test
    fun ownerCanBeClosedWhenNoTunWasEverTransferred() {
        val owner = LanternTunHandleOwner()
        owner.close()
        assertFalse(owner.hasHandle())
    }

    private class ScriptedConnection(
        private val requests: MutableList<String>,
    ) : LanternHandoffConnection {
        val textReplies = mutableListOf<String>()
        val fdReplies = mutableListOf<String>()
        var readFailure: Throwable? = null

        override fun readLine(maxChars: Int, timeoutMillis: Int): String {
            assertTrue(maxChars > 0)
            assertEquals(0, timeoutMillis) // Persistent idle wait; sidecar may take time before OPEN.
            if (requests.isEmpty()) {
                throw EOFException("sidecar closed").also { readFailure = it }
            }
            return requests.removeAt(0)
        }

        override fun sendText(line: String) {
            textReplies += line
        }

        override fun sendFileDescriptor(line: String, descriptor: FileDescriptor) {
            fdReplies += line
        }

        override fun close() = Unit
    }

    private class FakeTun(private val fd: Int) : LanternTunHandle {
        override val fileDescriptor = FileDescriptor()
        override val diagnosticFd: Int = fd
        var closed = false
        var closeCount = 0
        var failFirstClose = false

        override fun close() {
            closeCount++
            if (failFirstClose) {
                failFirstClose = false
                throw IllegalStateException("simulated close failure")
            }
            closed = true
        }
    }
}
