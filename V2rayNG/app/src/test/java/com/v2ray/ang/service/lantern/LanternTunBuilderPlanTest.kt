package com.v2ray.ang.service.lantern

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LanternTunBuilderPlanTest {
    private fun request(
        autoRoute: Boolean = true,
        inet4: List<LanternTunRequestParser.Prefix> = listOf(LanternTunRequestParser.Prefix("10.0.0.1", 32)),
        inet6: List<LanternTunRequestParser.Prefix> = emptyList(),
        routes4: List<LanternTunRequestParser.Prefix> = emptyList(),
        routes6: List<LanternTunRequestParser.Prefix> = emptyList(),
        excludes4: List<LanternTunRequestParser.Prefix> = emptyList(),
        routeRanges4: List<LanternTunRequestParser.Prefix> = emptyList(),
        dns: List<String> = listOf("1.1.1.1"),
    ) = LanternTunRequestParser.Request(
        mtu = 1500,
        autoRoute = autoRoute,
        inet4 = inet4,
        inet6 = inet6,
        dnsServers = dns,
        routes4 = routes4,
        routes6 = routes6,
        excludes4 = excludes4,
        excludes6 = emptyList(),
        routeRanges4 = routeRanges4,
        routeRanges6 = emptyList(),
    )

    @Test
    fun modernAndroidDefaultsToFullRoutesForConfiguredAddressFamilies() {
        val plan = LanternTunBuilderPlan.from(
            request(inet6 = listOf(LanternTunRequestParser.Prefix("fd00::1", 128))),
            33,
        )
        assertEquals(
            listOf(
                LanternTunRequestParser.Prefix("0.0.0.0", 0),
                LanternTunRequestParser.Prefix("::", 0),
            ),
            plan.routes,
        )
    }

    @Test
    fun modernAndroidUsesExplicitRoutesAndExclusions() {
        val route = LanternTunRequestParser.Prefix("10.10.0.0", 16)
        val exclude = LanternTunRequestParser.Prefix("192.168.0.0", 16)
        val plan = LanternTunBuilderPlan.from(
            request(routes4 = listOf(route), excludes4 = listOf(exclude)),
            33,
        )
        assertEquals(listOf(route), plan.routes)
        assertEquals(listOf(exclude), plan.excludedRoutes)
    }

    @Test
    fun legacyAndroidPrefersRouteRanges() {
        val range = LanternTunRequestParser.Prefix("10.0.0.0", 8)
        val exclude = LanternTunRequestParser.Prefix("192.168.0.0", 16)
        val plan = LanternTunBuilderPlan.from(
            request(routeRanges4 = listOf(range), excludes4 = listOf(exclude)),
            32,
        )
        assertEquals(listOf(range), plan.routes)
        assertTrue(plan.excludedRoutes.isEmpty())
    }


    @Test(expected = IllegalArgumentException::class)
    fun legacyAndroidRejectsExclusionsWithoutPrecomputedRouteRanges() {
        val exclude = LanternTunRequestParser.Prefix("192.168.0.0", 16)
        LanternTunBuilderPlan.from(
            request(excludes4 = listOf(exclude)),
            32,
        )
    }


    @Test
    fun radianceDefaultDnsIsAddedWhenEngineProvidesNoResolver() {
        val plan = LanternTunBuilderPlan.from(request(dns = emptyList()), 35)
        assertEquals(listOf(LanternTunBuilderPlan.DEFAULT_RADIANCE_DNS_SERVER), plan.dnsServers)
    }


    @Test
    fun bypassLanUsesPublicRoutesAndKeepsRadianceDnsReachable() {
        val plan = LanternTunBuilderPlan.from(
            request(routes4 = listOf(LanternTunRequestParser.Prefix("0.0.0.0", 0)), dns = emptyList()),
            35,
            bypassLan = true,
        )
        assertTrue(plan.routes.contains(LanternTunRequestParser.Prefix("0.0.0.0", 5)))
        assertTrue(plan.routes.contains(LanternTunRequestParser.Prefix("172.19.0.2", 32)))
        assertTrue(!plan.routes.contains(LanternTunRequestParser.Prefix("10.0.0.0", 8)))
        assertTrue(!plan.routes.contains(LanternTunRequestParser.Prefix("172.16.0.0", 12)))
        assertTrue(!plan.routes.contains(LanternTunRequestParser.Prefix("0.0.0.0", 0)))
    }

    @Test
    fun legacyBypassLanIntersectsEngineRouteRangesWithPublicRoutes() {
        val plan = LanternTunBuilderPlan.from(
            request(routeRanges4 = listOf(LanternTunRequestParser.Prefix("0.0.0.0", 0)), dns = emptyList()),
            32,
            bypassLan = true,
        )
        assertTrue(plan.routes.contains(LanternTunRequestParser.Prefix("172.19.0.2", 32)))
        assertTrue(!plan.routes.contains(LanternTunRequestParser.Prefix("192.168.0.0", 16)))
    }

    @Test
    fun autoRouteFalseInstallsNoRoutesOrDns() {
        val plan = LanternTunBuilderPlan.from(request(autoRoute = false), 35)
        assertTrue(plan.routes.isEmpty())
        assertTrue(plan.excludedRoutes.isEmpty())
        assertTrue(plan.dnsServers.isEmpty())
    }
}
