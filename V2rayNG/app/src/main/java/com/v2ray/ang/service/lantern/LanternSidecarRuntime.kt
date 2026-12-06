package com.v2ray.ang.service.lantern

import java.io.BufferedReader
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Starts the pinned Radiance sidecar and prepares both private IPC channels.
 *
 * It deliberately does not issue /connect: the caller must start the persistent
 * TUN handoff loop first, then request the engine connection.
 */
internal class LanternSidecarRuntime(
    private val processFactory: (List<String>, File, Map<String, String>) -> Process = { command, workingDirectory, environmentVariables ->
        ProcessBuilder(command).directory(workingDirectory).redirectErrorStream(true).apply {
            this.environment().putAll(environmentVariables)
        }.start()
    },
    private val handoffConnector: (File, Long) -> AndroidLanternHandoffConnection = { files, timeout ->
        AndroidLanternHandoffClient.connect(files, timeoutMillis = timeout)
    },
    private val logLine: (String) -> Unit = {},
) {
    data class Session(
        val control: LanternControlClient,
        val handoff: AndroidLanternHandoffConnection,
        val tunOwner: LanternTunHandleOwner,
        val resources: LanternSessionResources,
        val controlPort: Int,
    )

    fun start(
        filesDirectory: File,
        nativeLibraryDirectory: File,
        locale: String = Locale.getDefault().toLanguageTag(),
        startupTimeoutMillis: Long = DEFAULT_STARTUP_TIMEOUT_MILLIS,
    ): Session {
        require(startupTimeoutMillis > 0) { "startup timeout must be positive" }
        val executable = File(nativeLibraryDirectory, SIDECAR_BINARY_NAME)
        if (!executable.isFile || executable.length() <= 0L) {
            throw IOException("Lantern sidecar binary is missing for this device ABI")
        }
        if (!executable.canExecute() && !executable.setExecutable(true, true)) {
            throw IOException("Lantern sidecar binary is not executable")
        }

        val token = createControlToken()
        val config = LanternSidecarLaunchConfig.underFilesDirectory(
            filesDirectory = filesDirectory,
            controlToken = token,
            locale = locale,
        )
        val sidecarRoot = config.dataDirectory.parentFile
            ?: throw IOException("Lantern sidecar root directory is invalid")
        preparePrivateDirectory(sidecarRoot)
        preparePrivateDirectory(config.dataDirectory)
        preparePrivateDirectory(config.logDirectory)
        // Validate the Unix socket path before starting a process that would
        // otherwise fail asynchronously while binding its listener.
        AndroidLanternHandoffClient.socketPath(filesDirectory)

        val processEnvironment = mapOf(
            "HOME" to filesDirectory.absolutePath,
            // Android PIE processes do not inherit the Java app's native-loader namespace.
            "LD_LIBRARY_PATH" to nativeLibraryDirectory.absolutePath,
            "RADIANCE_LOG_LEVEL" to "warn",
        )
        val process = processFactory(
            listOf(executable.absolutePath) + config.arguments(),
            sidecarRoot,
            processEnvironment,
        )
        val portFuture = CompletableFuture<Int>()
        Thread(
            { consumeOutput(process, portFuture, token) },
            "Lantern-sidecar-output",
        ).apply {
            isDaemon = true
            start()
        }

        var control: LanternControlClient? = null
        var handoff: AndroidLanternHandoffConnection? = null
        try {
            val port = try {
                portFuture.get(startupTimeoutMillis, TimeUnit.MILLISECONDS)
            } catch (error: Exception) {
                if (!process.isAlive) {
                    throw IOException("Lantern sidecar exited before publishing its control port", error)
                }
                throw IOException("Timed out waiting for Lantern sidecar control port", error)
            }
            if (!process.isAlive) throw IOException("Lantern sidecar exited during startup")

            val activeControl = LanternControlClient(
                port = port,
                token = token,
                connectTimeoutMillis = CONTROL_CONNECT_TIMEOUT_MILLIS,
                readTimeoutMillis = CONTROL_READ_TIMEOUT_MILLIS,
            )
            control = activeControl
            val health = activeControl.health()
            if (!health.ok || health.status != "ready") {
                throw IOException("Lantern sidecar control endpoint is not ready")
            }
            if (!process.isAlive) throw IOException("Lantern sidecar exited during control initialization")

            val activeHandoff = handoffConnector(filesDirectory, startupTimeoutMillis)
            handoff = activeHandoff
            if (!process.isAlive) throw IOException("Lantern sidecar exited during TUN handoff setup")

            val tunOwner = LanternTunHandleOwner()
            val processOwner = ProcessOwner(process, activeControl)
            val resources = LanternSessionResources(
                process = processOwner,
                controlChannel = activeControl,
                tunHandoffChannel = activeHandoff,
                tunInterface = tunOwner,
            )
            return Session(
                control = activeControl,
                handoff = activeHandoff,
                tunOwner = tunOwner,
                resources = resources,
                controlPort = port,
            )
        } catch (error: Throwable) {
            runCatching { control?.cancel() }
            runCatching { handoff?.close() }
            runCatching { control?.close() }
            stopFailedProcess(process)
            throw error
        }
    }

    private fun consumeOutput(process: Process, portFuture: CompletableFuture<Int>, controlToken: String) {
        try {
            BufferedReader(InputStreamReader(process.inputStream, StandardCharsets.UTF_8)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    val marker = CONTROL_PORT_MARKER.find(line)
                    if (marker != null && !portFuture.isDone) {
                        val port = marker.groupValues[1].toIntOrNull()
                        if (port != null && port in 1..65535) {
                            portFuture.complete(port)
                        } else {
                            portFuture.completeExceptionally(IOException("sidecar published an invalid control port"))
                        }
                    }
                    val safeLine = line.replace(controlToken, "[REDACTED]").take(500)
                    runCatching { logLine(safeLine) }
                }
            }
            if (!portFuture.isDone) {
                portFuture.completeExceptionally(IOException("sidecar output ended before control port was published"))
            }
        } catch (error: Throwable) {
            portFuture.completeExceptionally(error)
        }
    }

    private fun preparePrivateDirectory(directory: File) {
        if (!directory.exists() && !directory.mkdirs()) {
            throw IOException("could not create private Lantern directory")
        }
        if (!directory.isDirectory ||
            !directory.setReadable(false, false) ||
            !directory.setWritable(false, false) ||
            !directory.setExecutable(false, false) ||
            !directory.setReadable(true, true) ||
            !directory.setWritable(true, true) ||
            !directory.setExecutable(true, true)
        ) {
            throw IOException("could not secure private Lantern directory")
        }
    }

    private fun stopFailedProcess(process: Process) {
        if (!process.isAlive) return
        process.destroy()
        try {
            if (!process.waitFor(FAILED_START_GRACE_MILLIS, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
                process.waitFor(FAILED_START_FORCE_MILLIS, TimeUnit.MILLISECONDS)
            }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            process.destroyForcibly()
        }
    }

    private fun createControlToken(): String {
        val bytes = ByteArray(CONTROL_TOKEN_BYTES)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private class ProcessOwner(
        private val process: Process,
        private val control: LanternControlClient,
    ) : LanternSidecarProcess {
        private val shutdownRequested = AtomicBoolean(false)

        override fun requestGracefulShutdown() {
            if (!shutdownRequested.compareAndSet(false, true)) return
            // SIGTERM is handled by the sidecar: it cancels any in-flight
            // ConnectVPN, closes Radiance and exits before TUN ownership ends.
            runCatching { control.cancel() }
            process.destroy()
        }

        override fun awaitExit(timeoutMillis: Long): Boolean =
            process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)

        override fun terminate() {
            process.destroyForcibly()
        }
    }

    private companion object {
        const val SIDECAR_BINARY_NAME = "liblantern.so"
        const val CONTROL_TOKEN_BYTES = 32
        const val CONTROL_CONNECT_TIMEOUT_MILLIS = 2_000
        const val CONTROL_READ_TIMEOUT_MILLIS = 5_000
        const val FAILED_START_GRACE_MILLIS = 1_000L
        const val FAILED_START_FORCE_MILLIS = 1_000L
        const val DEFAULT_STARTUP_TIMEOUT_MILLIS = 20_000L
        val CONTROL_PORT_MARKER = Regex("LANTERN_CONTROL_PORT=([0-9]{1,5})")
    }
}
