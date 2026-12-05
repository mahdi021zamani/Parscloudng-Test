package com.v2ray.ang.service.lantern

import java.io.Closeable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LanternSessionResourcesTest {
    private class FakeProcess(
        private val exitResults: MutableList<Boolean>,
        private val events: MutableList<String>,
    ) : LanternSidecarProcess {
        override fun requestGracefulShutdown() {
            events += "shutdown"
        }

        override fun awaitExit(timeoutMillis: Long): Boolean {
            events += "wait:$timeoutMillis"
            return if (exitResults.isEmpty()) false else exitResults.removeAt(0)
        }

        override fun terminate() {
            events += "terminate"
        }
    }

    private class FakeCloseable(
        private val name: String,
        private val events: MutableList<String>,
        private var failFirstClose: Boolean = false,
    ) : Closeable {
        var closeCount = 0
            private set

        override fun close() {
            closeCount++
            events += "close:$name"
            if (failFirstClose) {
                failFirstClose = false
                throw IllegalStateException("$name close failed")
            }
        }
    }

    @Test
    fun gracefulExitClosesChannelsBeforeTun() {
        val events = mutableListOf<String>()
        val control = FakeCloseable("control", events)
        val handoff = FakeCloseable("handoff", events)
        val tun = FakeCloseable("tun", events)
        val resources = LanternSessionResources(
            FakeProcess(mutableListOf(true), events),
            control,
            handoff,
            tun,
        )

        val result = resources.shutdown()

        assertTrue(result.processExited)
        assertTrue(result.resourcesClosed)
        assertTrue(result.failures.isEmpty())
        assertEquals(
            listOf("shutdown", "wait:5000", "close:control", "close:handoff", "close:tun"),
            events,
        )
    }

    @Test
    fun forcedTerminationMustBeConfirmedBeforeTunIsClosed() {
        val events = mutableListOf<String>()
        val control = FakeCloseable("control", events)
        val handoff = FakeCloseable("handoff", events)
        val tun = FakeCloseable("tun", events)
        val resources = LanternSessionResources(
            FakeProcess(mutableListOf(false, true), events),
            control,
            handoff,
            tun,
        )

        val result = resources.shutdown()

        assertTrue(result.processExited)
        assertTrue(result.resourcesClosed)
        assertEquals(
            listOf(
                "shutdown",
                "wait:5000",
                "terminate",
                "wait:2000",
                "close:control",
                "close:handoff",
                "close:tun",
            ),
            events,
        )
    }

    @Test
    fun unconfirmedProcessExitKeepsEveryChannelAndTunOpenAndCanRetry() {
        val events = mutableListOf<String>()
        val control = FakeCloseable("control", events)
        val handoff = FakeCloseable("handoff", events)
        val tun = FakeCloseable("tun", events)
        val process = FakeProcess(mutableListOf(false, false, true), events)
        val resources = LanternSessionResources(process, control, handoff, tun)

        val first = resources.shutdown()

        assertFalse(first.processExited)
        assertFalse(first.resourcesClosed)
        assertEquals(0, control.closeCount)
        assertEquals(0, handoff.closeCount)
        assertEquals(0, tun.closeCount)

        val second = resources.shutdown()

        assertTrue(second.processExited)
        assertTrue(second.resourcesClosed)
        assertEquals(1, control.closeCount)
        assertEquals(1, handoff.closeCount)
        assertEquals(1, tun.closeCount)
        assertEquals(1, events.count { it == "shutdown" })
    }

    @Test
    fun failedChannelCloseCanBeRetriedWithoutDoubleClosingOtherResources() {
        val events = mutableListOf<String>()
        val control = FakeCloseable("control", events, failFirstClose = true)
        val handoff = FakeCloseable("handoff", events)
        val tun = FakeCloseable("tun", events)
        val resources = LanternSessionResources(
            FakeProcess(mutableListOf(true, true), events),
            control,
            handoff,
            tun,
        )

        val first = resources.shutdown()
        assertTrue(first.processExited)
        assertFalse(first.resourcesClosed)
        assertEquals(1, handoff.closeCount)
        assertEquals(1, tun.closeCount)

        val second = resources.shutdown()
        assertTrue(second.resourcesClosed)
        assertEquals(2, control.closeCount)
        assertEquals(1, handoff.closeCount)
        assertEquals(1, tun.closeCount)
    }
}
