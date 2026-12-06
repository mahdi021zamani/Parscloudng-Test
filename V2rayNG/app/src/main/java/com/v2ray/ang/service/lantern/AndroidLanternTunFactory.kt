package com.v2ray.ang.service.lantern

import android.net.IpPrefix
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import java.net.InetAddress

/**
 * Converts validated Radiance TUN options into an Android Builder plan.
 *
 * This adapter is intentionally independent from CoreVpnService. The caller
 * must supply PARSCLOUD's per-app/LAN/bypass policy before this factory is
 * wired into the live service.
 */
internal data class LanternTunBuilderPlan(
    val addresses: List<LanternTunRequestParser.Prefix>,
    val dnsServers: List<String>,
    val routes: List<LanternTunRequestParser.Prefix>,
    val excludedRoutes: List<LanternTunRequestParser.Prefix>,
) {
    companion object {
        const val DEFAULT_RADIANCE_DNS_SERVER = "172.19.0.2"

        fun from(request: LanternTunRequestParser.Request, sdkInt: Int): LanternTunBuilderPlan {
            val addresses = request.inet4 + request.inet6
            if (!request.autoRoute) {
                return LanternTunBuilderPlan(addresses, emptyList(), emptyList(), emptyList())
            }

            val routes = mutableListOf<LanternTunRequestParser.Prefix>()
            val excluded = mutableListOf<LanternTunRequestParser.Prefix>()
            if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
                routes += request.routes4.ifEmpty {
                    if (request.inet4.isNotEmpty()) listOf(LanternTunRequestParser.Prefix("0.0.0.0", 0)) else emptyList()
                }
                routes += request.routes6.ifEmpty {
                    if (request.inet6.isNotEmpty()) listOf(LanternTunRequestParser.Prefix("::", 0)) else emptyList()
                }
                excluded += request.excludes4
                excluded += request.excludes6
            } else {
                // Older Android releases cannot express excluded routes. Never
                // silently drop an engine exclusion: Radiance must provide the
                // precomputed route_ranges for each address family it excludes.
                if (request.excludes4.isNotEmpty() && request.routeRanges4.isEmpty()) {
                    throw IllegalArgumentException("Legacy Android requires route_ranges4 for IPv4 exclusions")
                }
                if (request.excludes6.isNotEmpty() && request.routeRanges6.isEmpty()) {
                    throw IllegalArgumentException("Legacy Android requires route_ranges6 for IPv6 exclusions")
                }
                routes += request.routeRanges4.ifEmpty {
                    request.routes4.ifEmpty {
                        if (request.inet4.isNotEmpty()) listOf(LanternTunRequestParser.Prefix("0.0.0.0", 0)) else emptyList()
                    }
                }
                routes += request.routeRanges6.ifEmpty {
                    request.routes6.ifEmpty {
                        if (request.inet6.isNotEmpty()) listOf(LanternTunRequestParser.Prefix("::", 0)) else emptyList()
                    }
                }
            }

            return LanternTunBuilderPlan(
                addresses = addresses,
                // Radiance's bridge intentionally ships no DNS list; the
                // reference Android adapter uses this in-tunnel resolver so
                // port-53 traffic is handled by Radiance's DNS hijack.
                dnsServers = request.dnsServers.ifEmpty { listOf(DEFAULT_RADIANCE_DNS_SERVER) },
                routes = routes.distinct(),
                excludedRoutes = excluded.distinct(),
            )
        }
    }
}

/** Android-owned TUN descriptor returned to the handoff handler. */
internal class AndroidLanternTunHandle(
    private val descriptor: ParcelFileDescriptor,
) : LanternTunHandle {
    override val fileDescriptor
        get() = descriptor.fileDescriptor

    override val diagnosticFd: Int
        get() = descriptor.fd

    override fun close() = descriptor.close()
}

/**
 * Establishes the TUN only after the engine sends a validated OPEN request.
 * configurePolicy is the explicit seam for PARSCLOUD's VPN policy; it must
 * not alter the engine-provided interface addresses or silently widen routes.
 */
internal class AndroidLanternTunFactory(
    private val service: VpnService,
    private val configurePolicy: (VpnService.Builder, LanternTunRequestParser.Request) -> Unit,
    private val sessionName: String = "PARSCLOUD — Lantern",
) : LanternTunFactory {

    override fun establish(request: LanternTunRequestParser.Request): LanternTunHandle {
        val plan = LanternTunBuilderPlan.from(request, Build.VERSION.SDK_INT)
        val builder = service.Builder()
            .setSession(sessionName)
            .setMtu(request.mtu)

        plan.addresses.forEach { builder.addAddress(it.address, it.prefixLength) }
        plan.dnsServers.forEach { builder.addDnsServer(InetAddress.getByName(it)) }
        plan.routes.forEach { builder.addRoute(it.address, it.prefixLength) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            plan.excludedRoutes.forEach {
                builder.excludeRoute(IpPrefix(InetAddress.getByName(it.address), it.prefixLength))
            }
        }

        configurePolicy(builder, request)
        val established = builder.establish()
            ?: throw IllegalStateException("Android could not establish the Lantern VPN interface")
        return AndroidLanternTunHandle(established)
    }
}
