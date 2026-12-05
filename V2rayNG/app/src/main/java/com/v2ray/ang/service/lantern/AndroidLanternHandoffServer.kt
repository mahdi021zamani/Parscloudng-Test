package com.v2ray.ang.service.lantern

import android.net.LocalServerSocket
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets

/**
 * Session-private filesystem Unix-domain listener for the Radiance sidecar.
 *
 * The socket lives below app-private filesDir. A caller supplies a unique
 * session token, so a stale socket from a killed process is never silently
 * reused or deleted. The listener must be created before the sidecar starts.
 */
internal class AndroidLanternHandoffServer private constructor(
    private val socketFile: File,
    private val server: LocalServerSocket,
) : Closeable {
    val socketPath: String
        get() = socketFile.absolutePath

    fun accept(): AndroidLanternHandoffConnection =
        AndroidLanternHandoffConnection(server.accept())

    override fun close() {
        try {
            server.close()
        } finally {
            // This path was created by this instance after a non-existence
            // check; it is safe to remove when this listener is retired.
            if (socketFile.exists() && !socketFile.delete()) {
                throw IOException("could not remove Lantern handoff socket path")
            }
        }
    }

    companion object {
        fun create(filesDir: File, sessionToken: String): AndroidLanternHandoffServer {
            require(sessionToken.matches(Regex("[A-Za-z0-9_-]{1,48}"))) {
                "invalid Lantern session token"
            }
            val directory = File(filesDir, "lantern-ipc")
            if (!directory.exists() && !directory.mkdirs()) {
                throw IOException("could not create private Lantern IPC directory")
            }
            require(directory.isDirectory) { "Lantern IPC path is not a directory" }

            val socketFile = File(directory, "handoff-$sessionToken.sock")
            val pathBytes = socketFile.absolutePath.toByteArray(StandardCharsets.UTF_8)
            // Linux sockaddr_un.sun_path is 108 bytes including NUL. Keep a
            // margin for platform-specific path handling.
            require(pathBytes.size < MAX_SOCKET_PATH_BYTES) {
                "Lantern socket path is too long"
            }
            if (socketFile.exists()) {
                throw IOException("Lantern socket path already exists")
            }

            return AndroidLanternHandoffServer(
                socketFile = socketFile,
                // Android exposes LocalServerSocket(String), not File.
                server = LocalServerSocket(socketFile.absolutePath),
            )
        }

        private const val MAX_SOCKET_PATH_BYTES = 100
    }
}
