package com.v2ray.ang.service.lantern

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Owns one complete sidecar + TUN-handoff lifecycle.
 *
 * The handoff reader is started before /connect. Stop first asks the sidecar
 * to exit; LanternSessionResources confirms process exit before releasing the
 * channels and Android-owned TUN descriptors.
 */
internal class LanternSessionController(
    private val runtime: LanternSidecarRuntime,
    private val tunFactory: LanternTunFactory,
    private val onRejected: (LanternTunHandoffHandler.Result.Rejected) -> Unit = {},
    private val onTerminalHandoffFailure: (LanternTunHandoffHandler.Result.Rejected) -> Unit = {},
) {
    private val lifecycleLock = Any()

    @Volatile
    private var activeSession: LanternSidecarRuntime.Session? = null

    @Volatile
    private var stopping = false

    @Volatile
    private var handoffThread: Thread? = null

    private val startInProgress = AtomicBoolean(false)

    @Volatile
    private var startFinished: CountDownLatch? = null

    @Volatile
    private var startThread: Thread? = null

    /**
     * Blocking startup/connect operation. Invoke only from a worker thread.
     * Returns only after Radiance reports a successful /connect response.
     */
    fun start(
        filesDirectory: java.io.File,
        nativeLibraryDirectory: java.io.File,
        locale: String,
        isSessionCurrent: () -> Boolean,
        connectTimeoutSeconds: Long = DEFAULT_CONNECT_TIMEOUT_SECONDS,
    ): LanternControlResponse {
        check(startInProgress.compareAndSet(false, true)) { "Lantern startup is already in progress" }
        val completion = CountDownLatch(1)
        startFinished = completion
        startThread = Thread.currentThread()
        val session: LanternSidecarRuntime.Session
        try {
            if (!isSessionCurrent()) throw IOException("Lantern session was retired before startup")
            synchronized(lifecycleLock) {
                check(activeSession == null) { "Lantern session is already allocated" }
                stopping = false
                session = runtime.start(
                    filesDirectory = filesDirectory,
                    nativeLibraryDirectory = nativeLibraryDirectory,
                    locale = locale,
                )
                if (!isSessionCurrent()) {
                    session.resources.shutdown()
                    throw IOException("Lantern session was retired during sidecar startup")
                }
                activeSession = session

                val handler = LanternTunHandoffHandler(tunFactory)
                val loop = LanternTunHandoffLoop(
                    handler = handler,
                    connection = session.handoff,
                    tunOwner = session.tunOwner,
                    isCurrentGeneration = {
                        activeSession === session && !stopping && isSessionCurrent()
                    },
                    onRejected = { rejected ->
                        runCatching { onRejected(rejected) }
                        if (!stopping && rejected.code in TERMINAL_HANDOFF_ERRORS) {
                            runCatching { onTerminalHandoffFailure(rejected) }
                        }
                    },
                    onPreviousTunCloseFailure = { error ->
                        // The caller's logger receives the same callback path
                        // without treating a retained old descriptor as fatal.
                        runCatching {
                            onRejected(
                                LanternTunHandoffHandler.Result.Rejected(
                                    code = "PREVIOUS_TUN_CLOSE_FAILED",
                                    cause = error,
                                )
                            )
                        }
                    },
                )
                handoffThread = Thread(
                    {
                        try {
                            loop.run()
                        } catch (error: Throwable) {
                            val failure = LanternTunHandoffHandler.Result.Rejected(
                                code = "HANDOFF_LOOP_FAILED",
                                cause = error,
                            )
                            runCatching { onRejected(failure) }
                            if (!stopping) runCatching { onTerminalHandoffFailure(failure) }
                        }
                    },
                    HANDOFF_THREAD_NAME,
                ).apply {
                    isDaemon = true
                    start()
                }
            }

            if (!isSessionCurrent() || stopping || activeSession !== session) {
                throw IOException("Lantern session was retired before engine connect")
            }
            val response = connectWhenRadianceInitialized(session.control, connectTimeoutSeconds)
            if (!response.ok || !response.status.equals("connected", ignoreCase = true)) {
                throw IOException(
                    response.error?.takeIf { it.isNotBlank() }
                        ?: "Radiance did not confirm a connected Lantern tunnel",
                )
            }
            awaitLocalTunnelProxy(isSessionCurrent)
            if (!isSessionCurrent() || stopping || activeSession !== session) {
                throw IOException("Lantern start was superseded before connection completed")
            }
            return response
        } catch (error: Throwable) {
            runCatching { stop() }
            throw error
        } finally {
            startInProgress.set(false)
            completion.countDown()
            startFinished = null
            startThread = null
        }
    }

    /**
     * Idempotent, blocking stop. A false resourcesClosed result means the
     * sidecar did not confirm exit; callers must retry and must not release
     * any external VPN/session ownership yet.
     */
    fun stop(): LanternSessionResources.ShutdownResult? {
        val session = synchronized(lifecycleLock) {
            stopping = true
            activeSession
        } ?: run {
            synchronized(lifecycleLock) { stopping = false }
            return null
        }

        val result = session.resources.shutdown()
        if (result.resourcesClosed) {
            val worker = handoffThread
            if (worker != null && worker !== Thread.currentThread()) {
                try {
                    worker.join(HANDOFF_JOIN_TIMEOUT_MILLIS)
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            if (Thread.currentThread() !== startThread) {
                val startCompleted = runCatching {
                    startFinished?.await(START_COMPLETION_JOIN_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS) ?: true
                }.getOrDefault(false)
                if (!startCompleted) {
                    return result.copy(
                        resourcesClosed = false,
                        failures = result.failures + IOException("Lantern connect worker did not stop after sidecar exit"),
                    )
                }
            }
            synchronized(lifecycleLock) {
                if (activeSession === session) {
                    activeSession = null
                    handoffThread = null
                    stopping = false
                }
            }
        }
        return result
    }


    /**
     * The sidecar publishes its control listener before synchronous Radiance
     * initialization finishes. Retry only that explicit early-start error;
     * network/configuration failures from an actual ConnectVPN attempt are
     * returned immediately and are never duplicated.
     */
    private fun connectWhenRadianceInitialized(
        control: LanternControlClient,
        timeoutSeconds: Long,
    ): LanternControlResponse {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(RADIANCE_INIT_WAIT_MILLIS)
        while (true) {
            val response = control.connect(timeoutSeconds)
            if (response.ok || response.error?.contains(RADIANCE_NOT_INITIALIZED, ignoreCase = true) != true) {
                return response
            }
            if (System.nanoTime() >= deadline) return response
            Thread.sleep(RADIANCE_INIT_RETRY_DELAY_MILLIS)
        }
    }


    /**
     * Match the reference app's final readiness probe. /connect can report
     * success before Radiance's loopback tunnel proxy has finished binding.
     */
    private fun awaitLocalTunnelProxy(isSessionCurrent: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TUNNEL_PROXY_READY_TIMEOUT_MILLIS)
        var lastFailure: IOException? = null
        while (System.nanoTime() < deadline) {
            if (!isSessionCurrent() || stopping) {
                throw IOException("Lantern session was stopped before the tunnel proxy became ready")
            }
            try {
                Socket().use { socket ->
                    socket.connect(
                        InetSocketAddress(LOOPBACK_HOST, TUNNEL_PROXY_PORT),
                        TUNNEL_PROXY_PROBE_TIMEOUT_MILLIS,
                    )
                }
                return
            } catch (error: IOException) {
                lastFailure = error
            }
            Thread.sleep(TUNNEL_PROXY_RETRY_DELAY_MILLIS)
        }
        throw IOException("Radiance connected but its loopback tunnel proxy did not open", lastFailure)
    }

    fun isActive(): Boolean = activeSession != null && !stopping

    private companion object {
        const val DEFAULT_CONNECT_TIMEOUT_SECONDS = 180L
        const val RADIANCE_INIT_WAIT_MILLIS = 20_000L
        const val RADIANCE_INIT_RETRY_DELAY_MILLIS = 100L
        const val RADIANCE_NOT_INITIALIZED = "Radiance is not initialized"
        const val LOOPBACK_HOST = "127.0.0.1"
        const val TUNNEL_PROXY_PORT = 14986
        const val TUNNEL_PROXY_PROBE_TIMEOUT_MILLIS = 350
        const val TUNNEL_PROXY_RETRY_DELAY_MILLIS = 150L
        const val TUNNEL_PROXY_READY_TIMEOUT_MILLIS = 10_000L
        const val HANDOFF_JOIN_TIMEOUT_MILLIS = 2_000L
        const val START_COMPLETION_JOIN_TIMEOUT_MILLIS = 5_000L
        const val HANDOFF_THREAD_NAME = "PARSCLOUD-Lantern-TUN-handoff"
        val TERMINAL_HANDOFF_ERRORS = setOf(
            "STALE_SESSION",
            "INVALID_TUN_OPTIONS",
            "TUN_ESTABLISH_FAILED",
            "SOCKET_READ_FAILED",
            "FD_TRANSFER_FAILED",
        )
    }
}
