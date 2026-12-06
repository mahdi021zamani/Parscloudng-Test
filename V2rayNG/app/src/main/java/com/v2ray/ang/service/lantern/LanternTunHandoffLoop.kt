package com.v2ray.ang.service.lantern

import java.io.Closeable
import java.io.IOException

/**
 * Owns the latest Android TUN descriptor published to the sidecar.
 *
 * The next TUN becomes current only after its descriptor has been transferred
 * successfully. The previous Android descriptor can then be closed because
 * SCM_RIGHTS has already created the sidecar's independent descriptor.
 *
 * This owner must itself be closed only after the sidecar process has exited.
 */
internal class LanternTunHandleOwner : Closeable {
    private var current: LanternTunHandle? = null
    private val retired = mutableListOf<LanternTunHandle>()
    private var closeRequested = false

    @Synchronized
    fun replace(next: LanternTunHandle): Throwable? {
        if (closeRequested) {
            val failure = runCatching { next.close() }.exceptionOrNull()
            if (failure != null) retired += next
            return failure ?: IOException("TUN handoff completed after owner shutdown")
        }
        val previous = current
        current = next
        if (previous == null || previous === next) return null
        return runCatching { previous.close() }
            .exceptionOrNull()
            ?.also { retired += previous }
    }

    @Synchronized
    fun hasHandle(): Boolean = current != null

    @Synchronized
    override fun close() {
        closeRequested = true
        val failures = mutableListOf<Throwable>()

        retired.toList().forEach { handle ->
            runCatching { handle.close() }
                .onSuccess { retired.remove(handle) }
                .onFailure { failures += it }
        }

        val active = current
        if (active != null) {
            runCatching { active.close() }
                .onSuccess { if (current === active) current = null }
                .onFailure { failures += it }
        }

        if (failures.isNotEmpty()) {
            val first = failures.first()
            failures.drop(1).forEach(first::addSuppressed)
            throw IOException("Failed to close one or more Lantern TUN descriptors", first)
        }
    }
}

/**
 * Persistent reader for one sidecar lifetime. Radiance may request more than
 * one TUN over the same Unix stream as it restarts its tunnel.
 *
 * The loop does not close the active TUN or the connection on return: both
 * belong to LanternSessionResources, which closes them only after the
 * sidecar has confirmed exit.
 */
internal class LanternTunHandoffLoop(
    private val handler: LanternTunHandoffHandler,
    private val connection: LanternHandoffConnection,
    private val tunOwner: LanternTunHandleOwner,
    private val isCurrentGeneration: () -> Boolean,
    private val onRejected: (LanternTunHandoffHandler.Result.Rejected) -> Unit = {},
    private val onPreviousTunCloseFailure: (Throwable) -> Unit = {},
) {
    fun run() {
        while (isCurrentGeneration()) {
            when (val result = handler.handleOne(connection, isCurrentGeneration)) {
                is LanternTunHandoffHandler.Result.Transferred -> {
                    tunOwner.replace(result.tun)?.let(onPreviousTunCloseFailure)
                }

                is LanternTunHandoffHandler.Result.Rejected -> {
                    onRejected(result)
                    // Invalid options and a transient Builder failure reject
                    // only this OPEN. A stale session or broken stream cannot
                    // safely service another request on this connection.
                    if (result.code in TERMINAL_ERRORS) return
                }
            }
        }
    }

    private companion object {
        // The pinned Go relay closes its Unix connection after any ERR reply.
        // Every rejection therefore ends this sidecar handoff session.
        val TERMINAL_ERRORS = setOf(
            "STALE_SESSION",
            "INVALID_TUN_OPTIONS",
            "TUN_ESTABLISH_FAILED",
            "SOCKET_READ_FAILED",
            "FD_TRANSFER_FAILED",
        )
    }
}
