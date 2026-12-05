package com.v2ray.ang.service.lantern

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class LanternIpcProtocolTest {
    private val validOpen = """OPEN {"inet4_address":["10.0.0.2/32"],"mtu":1500}"""

    @Test
    fun parsesAndValidatesOpenRequest() {
        val parsed = LanternIpcProtocol.parseSidecarLine(validOpen)
        assertEquals("""{"inet4_address":["10.0.0.2/32"],"mtu":1500}""", parsed.tunOptionsJson)
    }

    @Test
    fun acceptsMaximumSizedTunOptionsWithFinalNewline() {
        val base = """{"inet4_address":["10.0.0.2/32"]}"""
        val payload = base + " ".repeat(LanternTunRequestParser.MAX_PAYLOAD_CHARS - base.length)
        val parsed = LanternIpcProtocol.parseSidecarLine("OPEN $payload\\n")
        assertEquals(payload, parsed.tunOptionsJson)
        assertEquals(LanternTunRequestParser.MAX_PAYLOAD_CHARS + 6, LanternIpcProtocol.MAX_LINE_CHARS)
    }

    @Test
    fun rejectsInvalidTunOptionsBeforeHandoff() {
        assertThrows(IllegalArgumentException::class.java) {
            LanternIpcProtocol.parseSidecarLine("""OPEN {"mtu":99999,"inet4_address":["10.0.0.2/32"]}""")
        }
    }

    @Test
    fun rejectsUnknownAndMultilineMessages() {
        assertThrows(IllegalArgumentException::class.java) {
            LanternIpcProtocol.parseSidecarLine("PING {}")
        }
        assertThrows(IllegalArgumentException::class.java) {
            LanternIpcProtocol.parseSidecarLine(validOpen + "\nOPEN {}")
        }
    }

    @Test
    fun encodesAndParsesOkReply() {
        val encoded = LanternIpcProtocol.encodeOk(17)
        assertEquals("OK 17\n", encoded)
        assertEquals(LanternIpcProtocol.AndroidReply.Ok(17),
            LanternIpcProtocol.parseAndroidReplyLine(encoded))
    }

    @Test
    fun encodesAndParsesErrorReply() {
        val encoded = LanternIpcProtocol.encodeError("TUN_ESTABLISH_FAILED")
        assertEquals("ERR TUN_ESTABLISH_FAILED\n", encoded)
        assertEquals(LanternIpcProtocol.AndroidReply.Error("TUN_ESTABLISH_FAILED"),
            LanternIpcProtocol.parseAndroidReplyLine(encoded))
    }

    @Test
    fun rejectsMalformedDescriptorAndErrorCode() {
        assertThrows(IllegalArgumentException::class.java) {
            LanternIpcProtocol.parseAndroidReplyLine("OK -1")
        }
        assertThrows(IllegalArgumentException::class.java) {
            LanternIpcProtocol.parseAndroidReplyLine("OK 2 extra")
        }
        assertThrows(IllegalArgumentException::class.java) {
            LanternIpcProtocol.encodeError("bad error")
        }
    }
}
