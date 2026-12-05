package com.v2ray.ang.service.lantern

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.SystemClock
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets

/**
 * Connects the Android VpnService process to the filesystem Unix listener
 * created by the Radiance sidecar (cmd/lanternsidecar/serveTunHandoff).
 *
 * The sidecar is the AF_UNIX server; Android is its single long-lived client.
 * Keep the returned connection open for the sidecar lifetime because engine
 * restarts can issue multiple sequential OPEN requests on the same stream.
 */
internal object AndroidLanternHandoffClient {
    private const val SOCKET_RELATIVE_PATH = "lantern-radiance/data/tun-handoff.sock"
    private const val MAX_SOCKET_PATH_BYTES = 100

    fun socketPath(filesDir: File): String {
        val path = File(filesDir, SOCKET_RELATIVE_PATH).absolutePath
        require(path.toByteArray(StandardCharsets.UTF_8).size < MAX_SOCKET_PATH_BYTES) {
            "Lantern handoff socket path is too long"
        }
        return path
    }

    /**
     * Wait for the sidecar listener and connect once. Call from an IO thread,
     * never the Android service main thread.
     */
    fun connect(
        filesDir: File,
        timeoutMillis: Long = 10_000L,
        retryDelayMillis: Long = 50L,
    ): AndroidLanternHandoffConnection {
        require(timeoutMillis > 0) { "connection timeout must be positive" }
        require(retryDelayMillis > 0) { "retry delay must be positive" }

        val path = socketPath(filesDir)
        val socketFile = File(path)
        val deadline = SystemClock.elapsedRealtime() + timeoutMillis
        var lastError: IOException? = null

        while (SystemClock.elapsedRealtime() < deadline) {
            if (socketFile.exists()) {
                val socket = LocalSocket()
                try {
                    socket.connect(
                        LocalSocketAddress(path, LocalSocketAddress.Namespace.FILESYSTEM)
                    )
                    return AndroidLanternHandoffConnection(socket)
                } catch (error: IOException) {
                    runCatching { socket.close() }
                    lastError = error
                }
            }
            try {
                Thread.sleep(retryDelayMillis)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("interrupted while waiting for Lantern handoff listener", interrupted)
            }
        }

        throw IOException("Radiance handoff listener did not become available at $path", lastError)
    }
}
