package com.v2ray.ang.service.lantern

import android.net.IpPrefix
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import com.v2ray.ang.AppConfig
import com.v2ray.ang.handler.SettingsManager
import java.net.InetAddress

/**
 * Converts validated Radiance TUN options into an Android Builder plan.
 *
 * This adapter is intentionally independent from CoreVpnService. It keeps
 * Radiance's address/route plan, applies PARSCLOUD's LAN-bypass preference,
 * and accepts the caller's per-app policy before establishing the interface.
 */
internal data class LanternTunBuilderPlan(
    val addresses: List<LanternTunRequestParser.Prefix>,
    val dnsServers: List<String>,
    val routes: List<LanternTunRequestParser.Prefix>,
    val excludedRoutes: List<LanternTunRequestParser.Prefix>,
) {
    companion object {
        const val DEFAULT_RADIANCE_DNS_SERVER = "172.19.0.2"

        private fun parsePrefix(value: String): LanternTunRequestParser.Prefix {
            val parts = value.split('/')
            require(parts.size == 2)
            return LanternTunRequestParser.Prefix(parts[0], parts[1].toInt())
        }

        private fun intersectPrefixes(
            first: LanternTunRequestParser.Prefix,
            second: LanternTunRequestParser.Prefix,
        ): LanternTunRequestParser.Prefix? {
            val firstBytes = InetAddress.getByName(first.address).address
            val secondBytes = InetAddress.getByName(second.address).address
            if (firstBytes.size != secondBytes.size) return null

            fun contains(
                parent: LanternTunRequestParser.Prefix,
                parentBytes: ByteArray,
                child: LanternTunRequestParser.Prefix,
                childBytes: ByteArray,
            ): Boolean {
                if (parent.prefixLength > child.prefixLength) return false
                val wholeBytes = parent.prefixLength / 8
                for (index in 0 until wholeBytes) {
                    if (parentBytes[index] != childBytes[index]) return false
                }
                val remainingBits = parent.prefixLength % 8
                if (remainingBits == 0) return true
                val mask = (0xff shl (8 - remainingBits)) and 0xff
                return (parentBytes[wholeBytes].toInt() and mask) ==
                    (childBytes[wholeBytes].toInt() and mask)
            }

            return when {
                contains(first, firstBytes, second, secondBytes) -> second
                contains(second, secondBytes, first, firstBytes) -> first
                else -> null
            }
        }

        fun from(
            request: LanternTunRequestParser.Request,
            sdkInt: Int,
            bypassLan: Boolean = false,
        ): LanternTunBuilderPlan {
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

            // Radiance's bridge intentionally ships no DNS list; the
            // reference Android adapter uses this in-tunnel resolver so
            // port-53 traffic is handled by Radiance's DNS hijack.
            val dnsServers = request.dnsServers.ifEmpty { listOf(DEFAULT_RADIANCE_DNS_SERVER) }
            val effectiveRoutes = if (bypassLan) {
                val public4 = AppConfig.ROUTED_IP_LIST.map(::parsePrefix)
                val public6 = listOf(
                    LanternTunRequestParser.Prefix("2000::", 3),
                    LanternTunRequestParser.Prefix("fc00::", 18),
                )
                val dnsHostRoutes = dnsServers.map { address ->
                    LanternTunRequestParser.Prefix(address, if (':' in address) 128 else 32)
                }
                routes.flatMap { route ->
                    (public4 + dnsHostRoutes + public6).mapNotNull { allowed ->
                        intersectPrefixes(route, allowed)
                    }
                }.distinct()
            } else {
                routes.distinct()
            }

            return LanternTunBuilderPlan(
                addresses = addresses,
                dnsServers = dnsServers,
                routes = effectiveRoutes,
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
        val plan = LanternTunBuilderPlan.from(
            request,
            Build.VERSION.SDK_INT,
            bypassLan = SettingsManager.routingRulesetsBypassLan(),
        )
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
