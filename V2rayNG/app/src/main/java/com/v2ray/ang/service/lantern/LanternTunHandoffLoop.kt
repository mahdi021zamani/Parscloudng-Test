package com.v2ray.ang.service.lantern

import java.io.Closeable\nimport java.io.IOException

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
        check(!closeRequested) { "TUN owner is shutting down" }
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


