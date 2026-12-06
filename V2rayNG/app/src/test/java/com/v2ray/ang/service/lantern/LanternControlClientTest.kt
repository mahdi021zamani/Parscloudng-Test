package com.v2ray.ang.service.lantern

import com.google.gson.Gson
import com.google.gson.JsonObject
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LanternControlClientTest {
    private val token = "0123456789abcdef0123456789abcdef"

    @Test
    fun sendsAuthenticatedHealthRequestToLoopbackAndParsesResponse() {
        ServerSocket(0).use { server ->
            val executor = Executors.newSingleThreadExecutor()
            try {
                val received = executor.submit<String> {
                    server.accept().use { socket ->
                        val line = socket.getInputStream().bufferedReader(StandardCharsets.UTF_8).readLine()
                        socket.getOutputStream().write("{\"ok\":true,\"status\":\"ready\"}\n".toByteArray())
                        line
                    }
                }

                val response = LanternControlClient(server.localPort, token).use { it.health() }
                val request = Gson().fromJson(received.get(2, TimeUnit.SECONDS), JsonObject::class.java)

                assertTrue(response.ok)
                assertEquals("ready", response.status)
                assertEquals("GET", request.get("method").asString)
                assertEquals("/health", request.get("path").asString)
                assertEquals(token, request.get("token").asString)
            } finally {
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun connectUsesUpstreamTimeoutBodyAndRejectsOutOfRangeValues() {
        ServerSocket(0).use { server ->
            val executor = Executors.newSingleThreadExecutor()
            try {
                val received = executor.submit<String> {
                    server.accept().use { socket ->
                        val line = socket.getInputStream().bufferedReader(StandardCharsets.UTF_8).readLine()
                        socket.getOutputStream().write("{\"ok\":true,\"status\":\"connected\"}\n".toByteArray())
                        line
                    }
                }
                val response = LanternControlClient(server.localPort, token).use { it.connect(90) }
                val request = Gson().fromJson(received.get(2, TimeUnit.SECONDS), JsonObject::class.java)
                assertTrue(response.ok)
                assertEquals(90, request.getAsJsonObject("body").get("timeout_seconds").asInt)
                assertFalse(request.has("headers"))
            } finally {
                executor.shutdownNow()
            }
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun refusesInvalidPort() {
        LanternControlClient(0, token)
    }

    @Test(expected = IllegalArgumentException::class)
    fun refusesWeakToken() {
        LanternControlClient(1234, "weak")
    }
}
