package com.v2ray.ang.service.lantern

/**
 * Pure translation of Radiance TunOptions into the Android route plan.
 *
 * Android 13 (API 33) supports explicit excluded routes. Older releases use
 * the engine's route-range fields. This class has no Android dependencies so
 * its routing decisions can be tested before Builder.establish() is called.
 */
object LanternTunBuilderPlan {
    const val ANDROID_TIRAMISU_API = 33
    const val DEFAULT_DNS = "172.19.0.2"

    data class Plan(
        val mtu: Int,
        val inet4: List<LanternTunRequestParser.Prefix>,
        val inet6: List<LanternTunRequestParser.Prefix>,
        val dnsServers: List<String>,
        val routes4: List<LanternTunRequestParser.Prefix>,
        val routes6: List<LanternTunRequestParser.Prefix>,
        val excludes4: List<LanternTunRequestParser.Prefix>,
        val excludes6: List<LanternTunRequestParser.Prefix>,
    )

    fun create(
        request: LanternTunRequestParser.Request,
        androidApi: Int,
    ): Plan {
        require(androidApi >= 29) { "Lantern requires Android API 29 or newer" }

        if (!request.autoRoute) {
            return Plan(
                mtu = request.mtu,
                inet4 = request.inet4,
                inet6 = request.inet6,
                dnsServers = emptyList(),
                routes4 = emptyList(),
                routes6 = emptyList(),
                excludes4 = emptyList(),
                excludes6 = emptyList(),
            )
        }

        val modernRoutes = androidApi >= ANDROID_TIRAMISU_API
        val sourceRoutes4 = if (modernRoutes) request.routes4 else request.routeRanges4
        val sourceRoutes6 = if (modernRoutes) request.routes6 else request.routeRanges6
        val routes4 = sourceRoutes4.ifEmpty {
            if (request.inet4.isNotEmpty()) listOf(prefix("0.0.0.0", 0)) else emptyList()
        }
        val routes6 = sourceRoutes6.ifEmpty {
            if (request.inet6.isNotEmpty()) listOf(prefix("::", 0)) else emptyList()
        }

        return Plan(
            mtu = request.mtu,
            inet4 = request.inet4,
            inet6 = request.inet6,
            dnsServers = request.dnsServers.ifEmpty { listOf(DEFAULT_DNS) },
            routes4 = routes4,
            routes6 = routes6,
            excludes4 = if (modernRoutes) request.excludes4 else emptyList(),
            excludes6 = if (modernRoutes) request.excludes6 else emptyList(),
        )
    }

    private fun prefix(address: String, prefixLength: Int) =
        LanternTunRequestParser.Prefix(address, prefixLength)
}
