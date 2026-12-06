package com.v2ray.ang.service.lantern

import java.io.Closeable

/**
 * Minimal process contract needed by the Lantern session resource owner.
 * Implementations must not report exit until the child can no longer use its
 * inherited/received TUN descriptor.
 */
internal interface LanternSidecarProcess {
    fun requestGracefulShutdown()
    fun awaitExit(timeoutMillis: Long): Boolean
    fun terminate()
}

/**
 * Owns only resources acquired for one Lantern session.
 *
 * Shutdown is deliberately two-phase: the sidecar must be confirmed exited
 * before either IPC channel or the Android TUN descriptor is closed. If the
 * process survives both waits, the TUN remains open and shutdown can be
 * retried; this avoids invalidating a descriptor still used by the child.
 *
 * Call shutdown from a worker thread, never the Android service main thread.
 */
internal class LanternSessionResources(
    private val process: LanternSidecarProcess,
    private val controlChannel: Closeable,
    private val tunHandoffChannel: Closeable,
    private val tunInterface: Closeable,
    private val gracefulTimeoutMillis: Long = DEFAULT_GRACEFUL_TIMEOUT_MILLIS,
    private val forcedTimeoutMillis: Long = DEFAULT_FORCED_TIMEOUT_MILLIS,
) {
    data class ShutdownResult(
        val processExited: Boolean,
        val resourcesClosed: Boolean,
        val failures: List<Throwable>,
    )

    private var shutdownRequested = false
    private var controlClosed = false
    private var handoffClosed = false
    private var tunClosed = false

    init {
        require(gracefulTimeoutMillis > 0) { "graceful timeout must be positive" }
        require(forcedTimeoutMillis > 0) { "forced timeout must be positive" }
    }

    @Synchronized
    fun shutdown(): ShutdownResult {
        val failures = mutableListOf<Throwable>()

        if (!shutdownRequested) {
            shutdownRequested = true
            runCatching { process.requestGracefulShutdown() }
                .onFailure { failures += it }
        }

        var exited = awaitExit(gracefulTimeoutMillis, failures)
        if (!exited) {
            runCatching { process.terminate() }.onFailure { failures += it }
            exited = awaitExit(forcedTimeoutMillis, failures)
        }

        // Never close the TUN (or its handoff channel) while the child may
        // still be using the descriptor. A later call can retry shutdown.
        if (!exited) {
            return ShutdownResult(
                processExited = false,
                resourcesClosed = false,
                failures = failures,
            )
        }

        closeOnce(controlChannel, controlClosed, failures) { controlClosed = true }
        closeOnce(tunHandoffChannel, handoffClosed, failures) { handoffClosed = true }
        closeOnce(tunInterface, tunClosed, failures) { tunClosed = true }

        return ShutdownResult(
            processExited = true,
            resourcesClosed = controlClosed && handoffClosed && tunClosed,
            failures = failures,
        )
    }

    private fun awaitExit(timeoutMillis: Long, failures: MutableList<Throwable>): Boolean =
        runCatching { process.awaitExit(timeoutMillis) }
            .onFailure { failures += it }
            .getOrDefault(false)

    private inline fun closeOnce(
        resource: Closeable,
        alreadyClosed: Boolean,
        failures: MutableList<Throwable>,
        markClosed: () -> Unit,
    ) {
        if (alreadyClosed) return
        runCatching { resource.close() }
            .onSuccess { markClosed() }
            .onFailure { failures += it }
    }

    private companion object {
        const val DEFAULT_GRACEFUL_TIMEOUT_MILLIS = 5_000L
        const val DEFAULT_FORCED_TIMEOUT_MILLIS = 2_000L
    }
}
