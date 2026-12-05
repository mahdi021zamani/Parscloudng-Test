package com.v2ray.ang.service.lantern

import java.io.FileDescriptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LanternTunHandoffHandlerTest {
    private val validOpen = """OPEN {"inet4_address":["10.0.0.1/32"]}""" + "\n"

    @Test
    fun validOpenEstablishesTunAndAttachesDescriptorToOkReply() {
        val tun = FakeTun()
        val connection = FakeConnection(validOpen)
        val handler = LanternTunHandoffHandler(LanternTunFactory { tun })

        val result = handler.handleOne(connection) { true }

        assertTrue(result is LanternTunHandoffHandler.Result.Transferred)
        assertSame(tun, (result as LanternTunHandoffHandler.Result.Transferred).tun)
        assertEquals("OK 41\n", connection.fdReply)
        assertSame(tun.fileDescriptor, connection.sentDescriptor)
        assertTrue(connection.textReplies.isEmpty())
        assertFalse(tun.closed)
    }

    @Test
    fun invalidOptionsAreRejectedBeforeTunFactoryRuns() {
        var factoryCalled = false
        val connection = FakeConnection("OPEN not-json\n")
        val handler = LanternTunHandoffHandler(LanternTunFactory {
            factoryCalled = true
            FakeTun()
        })

        val result = handler.handleOne(connection) { true }

        assertEquals("INVALID_TUN_OPTIONS", (result as LanternTunHandoffHandler.Result.Rejected).code)
        assertFalse(factoryCalled)
        assertEquals("ERR INVALID_TUN_OPTIONS\n", connection.textReplies.single())
    }

    @Test
    fun tunEstablishFailureReturnsErrorWithoutDescriptor() {
        val connection = FakeConnection(validOpen)
        val handler = LanternTunHandoffHandler(LanternTunFactory {
            error("builder establish failed")
        })

        val result = handler.handleOne(connection) { true }

        assertEquals("TUN_ESTABLISH_FAILED", (result as LanternTunHandoffHandler.Result.Rejected).code)
        assertEquals("ERR TUN_ESTABLISH_FAILED\n", connection.textReplies.single())
        assertEquals(null, connection.sentDescriptor)
    }

    @Test
    fun failedDescriptorTransferClosesNewTun() {
        val tun = FakeTun()
        val connection = FakeConnection(validOpen).apply {
            failDescriptorSend = true
        }
        val handler = LanternTunHandoffHandler(LanternTunFactory { tun })

        val result = handler.handleOne(connection) { true }

        assertEquals("FD_TRANSFER_FAILED", (result as LanternTunHandoffHandler.Result.Rejected).code)
        assertTrue(tun.closed)
    }

    @Test
    fun staleGenerationDoesNotReadSocketOrEstablishTun() {
        var factoryCalled = false
        val connection = FakeConnection(validOpen)
        val handler = LanternTunHandoffHandler(LanternTunFactory {
            factoryCalled = true
            FakeTun()
        })

        val result = handler.handleOne(connection) { false }

        assertEquals("STALE_SESSION", (result as LanternTunHandoffHandler.Result.Rejected).code)
        assertFalse(connection.readCalled)
        assertFalse(factoryCalled)
        assertEquals("ERR STALE_SESSION\n", connection.textReplies.single())
    }

    private class FakeConnection(private val request: String) : LanternHandoffConnection {
        val textReplies = mutableListOf<String>()
        var fdReply: String? = null
        var sentDescriptor: FileDescriptor? = null
        var readCalled = false
        var failDescriptorSend = false

        override fun readLine(maxChars: Int, timeoutMillis: Int): String {
            readCalled = true
            assertTrue(maxChars > 0)
            assertTrue(timeoutMillis >= 0)
            return request
        }

        override fun close() = Unit

        override fun sendText(line: String) {
            textReplies += line
        }

        override fun sendFileDescriptor(line: String, descriptor: FileDescriptor) {
            if (failDescriptorSend) error("sendmsg failed")
            fdReply = line
            sentDescriptor = descriptor
        }
    }

    private class FakeTun : LanternTunHandle {
        override val fileDescriptor = FileDescriptor()
        override val diagnosticFd = 41
        var closed = false

        override fun close() {
            closed = true
        }
    }
}
