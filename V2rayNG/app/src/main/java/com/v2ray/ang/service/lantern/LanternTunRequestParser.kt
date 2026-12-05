package com.v2ray.ang.service.lantern

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.net.Inet6Address
import java.net.InetAddress

/**
 * Strict, side-effect-free parser for Radiance's serialized TunOptions.
 *
 * This class deliberately does not establish a VPN, open sockets, or touch
 * service state. It is the validation boundary used before the Android
 * VpnService.Builder is ever created.
 */
object LanternTunRequestParser {
    const val MAX_PAYLOAD_CHARS = 64 * 1024
    private const val MAX_PREFIXES_PER_FIELD = 64
    private const val MAX_DNS_SERVERS = 8
    private const val MIN_MTU = 576
    private const val MAX_MTU = 9000

    data class Prefix(val address: String, val prefixLength: Int)

    data class Request(
        val mtu: Int,
        val autoRoute: Boolean,
        val inet4: List<Prefix>,
        val inet6: List<Prefix>,
        val dnsServers: List<String>,
        val routes4: List<Prefix>,
        val routes6: List<Prefix>,
        val excludes4: List<Prefix>,
        val excludes6: List<Prefix>,
        val routeRanges4: List<Prefix>,
        val routeRanges6: List<Prefix>,
    )

    fun parse(payload: String): Request {
        require(payload.isNotBlank()) { "empty TUN options payload" }
        require(payload.length <= MAX_PAYLOAD_CHARS) { "TUN options payload exceeds limit" }

        val root = try {
            JsonParser.parseString(payload)
        } catch (_: RuntimeException) {
            throw IllegalArgumentException("malformed TUN options JSON")
        }
        require(root.isJsonObject) { "TUN options must be a JSON object" }
        val json = root.asJsonObject

        val mtu = readInt(json, "mtu", 1500)
        require(mtu in MIN_MTU..MAX_MTU) { "MTU is outside the supported range" }
        val autoRoute = readBoolean(json, "auto_route", true)

        val inet4 = readPrefixes(json, "inet4_address", ipv6 = false)
        val inet6 = readPrefixes(json, "inet6_address", ipv6 = true)
        if (inet6.isNotEmpty()) {
            require(mtu >= 1280) { "IPv6 requires an MTU of at least 1280" }
        }
        // PARSCLOUD's current private-address/split-routing integration needs
        // an IPv4 interface address; fail closed rather than building a
        // partially configured tunnel that cannot pass the session checks.
        require(inet4.isNotEmpty()) { "the engine requested no IPv4 TUN address" }

        return Request(
            mtu = mtu,
            autoRoute = autoRoute,
            inet4 = inet4,
            inet6 = inet6,
            dnsServers = readDns(json),
            routes4 = readPrefixes(json, "routes4", ipv6 = false),
            routes6 = readPrefixes(json, "routes6", ipv6 = true),
            excludes4 = readPrefixes(json, "excludes4", ipv6 = false),
            excludes6 = readPrefixes(json, "excludes6", ipv6 = true),
            routeRanges4 = readPrefixes(json, "route_ranges4", ipv6 = false),
            routeRanges6 = readPrefixes(json, "route_ranges6", ipv6 = true),
        )
    }

    private fun readInt(json: JsonObject, key: String, default: Int): Int {
        val value = json.get(key) ?: return default
        require(value.isJsonPrimitive && value.asJsonPrimitive.isNumber) {
            "$key must be an integer"
        }
        val number = value.asJsonPrimitive.asNumber
        val parsed = runCatching { number.toInt() }.getOrElse {
            throw IllegalArgumentException("$key must be an integer")
        }
        require(number.toString().toDoubleOrNull() == parsed.toDouble()) {
            "$key must be an integer"
        }
        return parsed
    }

    private fun readBoolean(json: JsonObject, key: String, default: Boolean): Boolean {
        val value = json.get(key) ?: return default
        require(value.isJsonPrimitive && value.asJsonPrimitive.isBoolean) {
            "$key must be a boolean"
        }
        return value.asBoolean
    }

    private fun readDns(json: JsonObject): List<String> {
        val value = json.get("dns_servers") ?: return emptyList()
        require(value.isJsonArray) { "dns_servers must be an array" }
        val array = value.asJsonArray
        require(array.size() <= MAX_DNS_SERVERS) { "too many DNS servers" }
        return array.map { entry ->
            require(entry.isJsonPrimitive && entry.asJsonPrimitive.isString) {
                "DNS entries must be strings"
            }
            val address = entry.asString
            require(isIpLiteral(address)) { "DNS server must be an IP literal" }
            address
        }.distinct()
    }

    private fun readPrefixes(json: JsonObject, key: String, ipv6: Boolean): List<Prefix> {
        val value = json.get(key) ?: return emptyList()
        require(value.isJsonArray) { "$key must be an array" }
        val array = value.asJsonArray
        require(array.size() <= MAX_PREFIXES_PER_FIELD) { "too many entries in $key" }
        return array.map { entry ->
            require(entry.isJsonPrimitive && entry.asJsonPrimitive.isString) {
                "$key entries must be CIDR strings"
            }
            parsePrefix(entry.asString, ipv6, key)
        }.distinct()
    }

    private fun parsePrefix(value: String, ipv6: Boolean, field: String): Prefix {
        val slash = value.lastIndexOf('/')
        require(slash > 0 && slash == value.indexOf('/')) { "invalid CIDR in $field" }
        val address = value.substring(0, slash)
        val prefix = value.substring(slash + 1).toIntOrNull()
            ?: throw IllegalArgumentException("invalid prefix length in $field")
        require(isIpLiteral(address)) { "invalid IP address in $field" }
        val actualV6 = isIpv6Literal(address)
        require(actualV6 == ipv6) { "wrong IP family in $field" }
        val maxPrefix = if (ipv6) 128 else 32
        require(prefix in 0..maxPrefix) { "prefix length out of range in $field" }
        return Prefix(address, prefix)
    }

    private fun isIpLiteral(value: String): Boolean {
        if (value.isBlank() || value.length > 64 || '%' in value) return false
        if (':' !in value) {
            val parts = value.split('.')
            if (parts.size != 4) return false
            return parts.all { part ->
                part.isNotEmpty() &&
                    (part.length == 1 || part[0] != '0') &&
                    part.all(Char::isDigit) &&
                    part.toIntOrNull()?.let { it in 0..255 } == true
            }
        }
        if (!value.all { it in "0123456789abcdefABCDEF:." }) return false
        return runCatching { InetAddress.getByName(value) is Inet6Address }.getOrDefault(false)
    }

    private fun isIpv6Literal(value: String): Boolean = ':' in value && isIpLiteral(value)
}
