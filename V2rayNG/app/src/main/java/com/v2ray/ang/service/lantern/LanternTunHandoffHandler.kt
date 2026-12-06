package com.v2ray.ang.service.lantern

import java.io.Closeable
import java.io.FileDescriptor

/**
 * One accepted private-socket connection to the Radiance sidecar.
 *
 * Implementations must read exactly one newline-terminated line without
 * buffering bytes beyond that line. [sendFileDescriptor] must attach the
 * descriptor to the same Unix-socket message as [line] using SCM_RIGHTS;
 * writing the numeric descriptor alone is never a handoff.
 */
internal interface LanternHandoffConnection : Closeable {
    fun readLine(maxChars: Int, timeoutMillis: Int): String
    fun sendText(line: String)
    fun sendFileDescriptor(line: String, descriptor: FileDescriptor)
}

/** A TUN established and owned by the Android VpnService process. */
internal interface LanternTunHandle : Closeable {
    val fileDescriptor: FileDescriptor
    val diagnosticFd: Int
}

/** Creates an Android-owned TUN from already validated engine options. */
internal fun interface LanternTunFactory {
    fun establish(request: LanternTunRequestParser.Request): LanternTunHandle
}

/**
 * Handles one OPEN request. It intentionally does not own the connection or
 * the successfully transferred TUN: the session resource owner takes those
 * after [Result.Transferred] is returned.
 *
 * The generation predicate is checked both before and after TUN establishment
 * so a stale connect attempt cannot publish a TUN into a newer session.
 */
internal class LanternTunHandoffHandler(
    private val tunFactory: LanternTunFactory,
    private val readTimeoutMillis: Int = DEFAULT_READ_TIMEOUT_MILLIS,
) {
    sealed interface Result {
        data class Transferred(val tun: LanternTunHandle) : Result
        data class Rejected(val code: String, val cause: Throwable? = null) : Result
    }

    init {
        require(readTimeoutMillis >= 0) { "read timeout must be zero (infinite) or positive" }
    }

    fun handleOne(
        connection: LanternHandoffConnection,
        isCurrentGeneration: () -> Boolean,
    ): Result {
        if (!isCurrentGeneration()) {
            return reject(connection, ERROR_STALE_SESSION)
        }

        val line = try {
            connection.readLine(LanternIpcProtocol.MAX_LINE_CHARS, readTimeoutMillis)
        } catch (error: Throwable) {
            return Result.Rejected(ERROR_SOCKET_READ, error)
        }

        val open = try {
            LanternIpcProtocol.parseSidecarLine(line)
        } catch (error: Throwable) {
            return reject(connection, ERROR_INVALID_TUN_OPTIONS, error)
        }

        if (!isCurrentGeneration()) {
            return reject(connection, ERROR_STALE_SESSION)
        }

        val tun = try {
            tunFactory.establish(LanternTunRequestParser.parse(open.tunOptionsJson))
        } catch (error: Throwable) {
            return reject(connection, ERROR_TUN_ESTABLISH_FAILED, error)
        }

        if (!isCurrentGeneration()) {
            closeQuietly(tun)
            return reject(connection, ERROR_STALE_SESSION)
        }

        return try {
            connection.sendFileDescriptor(
                LanternIpcProtocol.encodeOk(tun.diagnosticFd),
                tun.fileDescriptor,
            )
            Result.Transferred(tun)
        } catch (error: Throwable) {
            closeQuietly(tun)
            Result.Rejected(ERROR_FD_TRANSFER_FAILED, error)
        }
    }

    private fun reject(
        connection: LanternHandoffConnection,
        code: String,
        cause: Throwable? = null,
    ): Result.Rejected {
        runCatching { connection.sendText(LanternIpcProtocol.encodeError(code)) }
            .onFailure { sendError -> cause?.addSuppressed(sendError) }
        return Result.Rejected(code, cause)
    }

    private fun closeQuietly(tun: LanternTunHandle) {
        runCatching { tun.close() }
    }

    private companion object {
        const val DEFAULT_READ_TIMEOUT_MILLIS = 0
        const val ERROR_STALE_SESSION = "STALE_SESSION"
        const val ERROR_SOCKET_READ = "SOCKET_READ_FAILED"
        const val ERROR_INVALID_TUN_OPTIONS = "INVALID_TUN_OPTIONS"
        const val ERROR_TUN_ESTABLISH_FAILED = "TUN_ESTABLISH_FAILED"
        const val ERROR_FD_TRANSFER_FAILED = "FD_TRANSFER_FAILED"
    }
}
