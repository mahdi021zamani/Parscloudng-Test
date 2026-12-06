package com.v2ray.ang.service.lantern

import com.google.gson.Gson
import com.google.gson.JsonElement
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

internal data class LanternControlResponse(
    val ok: Boolean = false,
    val status: String? = null,
    val error: String? = null,
    val tx: Long = 0,
    val rx: Long = 0,
    val data: JsonElement? = null,
)

/**
 * Authenticated client for the pinned sidecar's newline-delimited JSON
 * control protocol. Each request gets a fresh loopback TCP connection, as
 * expected by cmd/lanternsidecar/handleControl.
 */
internal class LanternControlClient(
    private val port: Int,
    private val token: String,
    private val connectTimeoutMillis: Int = DEFAULT_CONNECT_TIMEOUT_MILLIS,
    private val readTimeoutMillis: Int = DEFAULT_READ_TIMEOUT_MILLIS,
    private val socketFactory: () -> Socket = ::Socket,
) : Closeable {
    private val closed = AtomicBoolean(false)
    private val gson = Gson()

    init {
        require(port in 1..65535) { "control port must be a valid TCP port" }
        require(token.matches(CONTROL_TOKEN_PATTERN)) { "invalid control token" }
        require(connectTimeoutMillis > 0) { "connect timeout must be positive" }
        require(readTimeoutMillis > 0) { "read timeout must be positive" }
    }

    fun health(): LanternControlResponse = request("GET", "/health")

    fun cancel(): LanternControlResponse = request("POST", "/cancel")

    fun disconnect(): LanternControlResponse = request("POST", "/disconnect")

    fun connect(timeoutSeconds: Long = 180): LanternControlResponse {
        require(timeoutSeconds in 30L..300L) { "connect timeout must be between 30 and 300 seconds" }
        return request(
            method = "POST",
            path = "/connect",
            body = mapOf("timeout_seconds" to timeoutSeconds),
            responseTimeoutMillis = CONNECT_RESPONSE_TIMEOUT_MILLIS,
        )
    }

    fun status(): LanternControlResponse = request("GET", "/status")

    fun request(
        method: String,
        path: String,
        body: Map<String, Any?>? = null,
        responseTimeoutMillis: Int = readTimeoutMillis,
    ): LanternControlResponse {
        check(!closed.get()) { "Lantern control client is closed" }
        require(method == "GET" || method == "POST") { "unsupported control method" }
        require(path.matches(CONTROL_PATH_PATTERN)) { "invalid control path" }
        require(responseTimeoutMillis > 0) { "response timeout must be positive" }

        val socket = socketFactory()
        try {
            socket.connect(InetSocketAddress(LOOPBACK_HOST, port), connectTimeoutMillis)
            socket.soTimeout = responseTimeoutMillis
            val request = ControlRequest(method, path, token, body)
            val encoded = gson.toJson(request) + "\n"
            socket.getOutputStream().write(encoded.toByteArray(StandardCharsets.UTF_8))
            socket.getOutputStream().flush()

            val line = readBoundedLine(socket, MAX_RESPONSE_BYTES)
            val response = gson.fromJson(line, LanternControlResponse::class.java)
                ?: throw IOException("sidecar returned an empty control response")
            return response
        } finally {
            runCatching { socket.close() }
        }
    }

    override fun close() {
        closed.set(true)
    }

    private fun readBoundedLine(socket: Socket, maxBytes: Int): String {
        val output = ByteArrayOutputStream(minOf(maxBytes, 4096))
        val input = socket.getInputStream()
        while (output.size() < maxBytes) {
            val value = input.read()
            if (value < 0) throw IOException("sidecar closed before completing control response")
            if (value == '\n'.code) {
                return try {
                    StandardCharsets.UTF_8.newDecoder()
                        .decode(java.nio.ByteBuffer.wrap(output.toByteArray()))
                        .toString()
                } catch (error: Exception) {
                    throw IOException("sidecar control response is not valid UTF-8", error)
                }
            }
            if (value == '\r'.code) throw IOException("CR is not allowed in control responses")
            output.write(value)
        }
        throw IOException("sidecar control response exceeds size limit")
    }

    private data class ControlRequest(
        val method: String,
        val path: String,
        val token: String,
        val body: Map<String, Any?>?,
    )

    private companion object {
        const val LOOPBACK_HOST = "127.0.0.1"
        const val DEFAULT_CONNECT_TIMEOUT_MILLIS = 2_000
        const val DEFAULT_READ_TIMEOUT_MILLIS = 10_000
        const val CONNECT_RESPONSE_TIMEOUT_MILLIS = 305_000
        const val MAX_RESPONSE_BYTES = 1_048_576
        val CONTROL_TOKEN_PATTERN = Regex("[A-Fa-f0-9]{32,128}")
        val CONTROL_PATH_PATTERN = Regex("/[a-z][a-z0-9-]{0,31}")
    }
}
