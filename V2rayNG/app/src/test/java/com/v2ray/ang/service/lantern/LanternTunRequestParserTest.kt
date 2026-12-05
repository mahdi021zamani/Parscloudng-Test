package com.v2ray.ang.service.lantern

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LanternTunRequestParserTest {
    @Test
    fun parsesFullDualStackRequest() {
        val request = LanternTunRequestParser.parse(
            """
            {
              "mtu": 1420,
              "auto_route": true,
              "inet4_address": ["10.77.0.2/30"],
              "inet6_address": ["fd00::2/126"],
              "dns_servers": ["1.1.1.1", "2606:4700:4700::1111"],
              "routes4": ["0.0.0.0/0"],
              "routes6": ["::/0"],
              "excludes4": ["192.168.0.0/16"],
              "excludes6": ["fe80::/10"],
              "route_ranges4": ["10.0.0.0/8"],
              "route_ranges6": ["fd00::/8"]
            }
            """.trimIndent()
        )

        assertEquals(1420, request.mtu)
        assertTrue(request.autoRoute)
        assertEquals("10.77.0.2", request.inet4.single().address)
        assertEquals(30, request.inet4.single().prefixLength)
        assertEquals("fd00::2", request.inet6.single().address)
        assertEquals(2, request.dnsServers.size)
        assertEquals("0.0.0.0", request.routes4.single().address)
        assertEquals("::", request.routes6.single().address)
        assertEquals("192.168.0.0", request.excludes4.single().address)
        assertEquals("fe80::", request.excludes6.single().address)
        assertEquals("10.0.0.0", request.routeRanges4.single().address)
        assertEquals("fd00::", request.routeRanges6.single().address)
    }

    @Test
    fun appliesEngineCompatibleDefaults() {
        val request = LanternTunRequestParser.parse(
            """{"inet4_address":["10.0.0.2/24"]}"""
        )

        assertEquals(1500, request.mtu)
        assertTrue(request.autoRoute)
        assertTrue(request.dnsServers.isEmpty())
        assertTrue(request.routes4.isEmpty())
    }

    @Test
    fun acceptsExplicitAutoRouteFalse() {
        val request = LanternTunRequestParser.parse(
            """{"auto_route":false,"inet4_address":["10.0.0.2/24"]}"""
        )
        assertFalse(request.autoRoute)
    }

    @Test
    fun rejectsMissingIpv4Address() {
        assertInvalid("""{"inet6_address":["fd00::2/64"]}""")
    }

    @Test
    fun rejectsIpv6BelowMinimumMtu() {
        assertInvalid(
            """{"mtu":1200,"inet4_address":["10.0.0.2/24"],"inet6_address":["fd00::2/64"]}"""
        )
    }

    @Test
    fun rejectsOutOfRangeMtu() {
        assertInvalid("""{"mtu":12000,"inet4_address":["10.0.0.2/24"]}""")
    }

    @Test
    fun rejectsNonIntegerMtu() {
        assertInvalid("""{"mtu":1420.5,"inet4_address":["10.0.0.2/24"]}""")
    }

    @Test
    fun rejectsHostnameAsDnsServer() {
        assertInvalid(
            """{"inet4_address":["10.0.0.2/24"],"dns_servers":["dns.example.com"]}"""
        )
    }

    @Test
    fun rejectsWrongFamilyInRouteField() {
        assertInvalid(
            """{"inet4_address":["10.0.0.2/24"],"routes4":["fd00::/64"]}"""
        )
    }

    @Test
    fun rejectsInvalidPrefixLength() {
        assertInvalid(
            """{"inet4_address":["10.0.0.2/24"],"routes4":["10.0.0.0/33"]}"""
        )
    }

    @Test
    fun rejectsMalformedJsonAndOversizedPayload() {
        assertInvalid("""{"inet4_address":["10.0.0.2/24"]""")
        val oversized = "{\"inet4_address\":[\"10.0.0.2/24\"],\"padding\":\"" +
            "x".repeat(LanternTunRequestParser.MAX_PAYLOAD_CHARS) + "\"}"
        assertInvalid(oversized)
    }

    @Test
    fun rejectsTooManyRouteEntries() {
        val routes = (1..65).joinToString(",") { "\"10.0.${it}.0/24\"" }
        assertInvalid("""{"inet4_address":["10.0.0.2/24"],"routes4":[$routes]}""")
    }

    private fun assertInvalid(payload: String) {
        try {
            LanternTunRequestParser.parse(payload)
        } catch (_: IllegalArgumentException) {
            return
        }
        throw AssertionError("Expected invalid TUN request to be rejected")
    }
}
