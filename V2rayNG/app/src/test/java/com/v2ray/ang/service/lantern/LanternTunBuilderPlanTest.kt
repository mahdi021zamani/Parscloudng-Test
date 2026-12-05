package com.v2ray.ang.service.lantern

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LanternTunBuilderPlanTest {
    private fun parse(json: String) = LanternTunRequestParser.parse(json)

    @Test
    fun android13UsesExplicitRoutesAndExclusions() {
        val request = parse(
            """{
              "inet4_address":["10.77.0.2/30"],
              "inet6_address":["fd00::2/126"],
              "dns_servers":["1.1.1.1"],
              "routes4":["0.0.0.0/1","128.0.0.0/1"],
              "routes6":["::/0"],
              "excludes4":["192.168.0.0/16"],
              "excludes6":["fe80::/10"],
              "route_ranges4":["10.0.0.0/8"],
              "route_ranges6":["fd00::/8"]
            }"""
        )

        val plan = LanternTunBuilderPlan.create(request, androidApi = 33)
        assertEquals(request.routes4, plan.routes4)
        assertEquals(request.routes6, plan.routes6)
        assertEquals(request.excludes4, plan.excludes4)
        assertEquals(request.excludes6, plan.excludes6)
        assertEquals(listOf("1.1.1.1"), plan.dnsServers)
    }

    @Test
    fun preAndroid13UsesRouteRangesAndDoesNotApplyUnsupportedExclusions() {
        val request = parse(
            """{
              "inet4_address":["10.77.0.2/30"],
              "inet6_address":["fd00::2/126"],
              "routes4":["0.0.0.0/1"],
              "routes6":["::/0"],
              "excludes4":["192.168.0.0/16"],
              "excludes6":["fe80::/10"],
              "route_ranges4":["10.0.0.0/8"],
              "route_ranges6":["fd00::/8"]
            }"""
        )

        val plan = LanternTunBuilderPlan.create(request, androidApi = 32)
        assertEquals(request.routeRanges4, plan.routes4)
        assertEquals(request.routeRanges6, plan.routes6)
        assertTrue(plan.excludes4.isEmpty())
        assertTrue(plan.excludes6.isEmpty())
        assertEquals(listOf(LanternTunBuilderPlan.DEFAULT_DNS), plan.dnsServers)
    }

    @Test
    fun missingRoutesFallBackToDefaultRoutesForConfiguredFamilies() {
        val request = parse(
            """{
              "inet4_address":["10.77.0.2/30"],
              "inet6_address":["fd00::2/126"]
            }"""
        )

        val plan = LanternTunBuilderPlan.create(request, androidApi = 33)
        assertEquals(listOf(LanternTunRequestParser.Prefix("0.0.0.0", 0)), plan.routes4)
        assertEquals(listOf(LanternTunRequestParser.Prefix("::", 0)), plan.routes6)
    }

    @Test
    fun autoRouteFalsePreservesAddressesButDoesNotAddDnsOrRoutes() {
        val request = parse(
            """{
              "auto_route":false,
              "inet4_address":["10.77.0.2/30"],
              "inet6_address":["fd00::2/126"],
              "dns_servers":["1.1.1.1"],
              "routes4":["0.0.0.0/0"],
              "excludes4":["192.168.0.0/16"]
            }"""
        )

        val plan = LanternTunBuilderPlan.create(request, androidApi = 35)
        assertEquals(request.inet4, plan.inet4)
        assertEquals(request.inet6, plan.inet6)
        assertTrue(plan.dnsServers.isEmpty())
        assertTrue(plan.routes4.isEmpty())
        assertTrue(plan.excludes4.isEmpty())
    }

    @Test
    fun rejectsAndroidVersionsBelowApplicationMinimum() {
        val request = parse("""{"inet4_address":["10.77.0.2/30"]}""")
        try {
            LanternTunBuilderPlan.create(request, androidApi = 28)
        } catch (_: IllegalArgumentException) {
            return
        }
        throw AssertionError("Expected unsupported Android API to be rejected")
    }
}
