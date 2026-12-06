package com.v2ray.ang.service.lantern

import android.net.LocalSocket
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.FileDescriptor
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/**
 * Android implementation of the private AF_UNIX stream transport.
 *
 * Reads one byte at a time so it never consumes bytes belonging to a later
 * request. For the successful reply, LocalSocket attaches SCM_RIGHTS to the
 * same write as the OK line; the numeric fd is diagnostic only.
 */
internal class AndroidLanternHandoffConnection(
    private val socket: LocalSocket,
) : LanternHandoffConnection {

    override fun readLine(maxChars: Int, timeoutMillis: Int): String {
        require(maxChars > 0) { "maximum line length must be positive" }
        require(timeoutMillis >= 0) { "read timeout must be zero (infinite) or positive" }
        check(socket.isConnected) { "handoff socket is not connected" }
        socket.soTimeout = timeoutMillis

        val bytes = ByteArrayOutputStream(minOf(maxChars, 1024))
        val input = socket.inputStream
        while (true) {
            val next = input.read()
            if (next < 0) throw EOFException("sidecar closed before completing OPEN line")
            if (next == '\n'.code) {
                if (bytes.size() >= maxChars) throw IOException("IPC line exceeds configured limit")
                bytes.write(next)
                return decodeUtf8(bytes.toByteArray())
            }
            if (next == '\r'.code) throw IOException("CR is not allowed in IPC lines")
            // Reserve one byte for the terminating LF so the returned line
            // can never exceed maxChars, including its delimiter.
            if (bytes.size() >= maxChars - 1) throw IOException("IPC line exceeds configured limit")
            bytes.write(next)
        }
    }

    override fun sendText(line: String) {
        validateReplyLine(line)
        check(socket.isConnected) { "handoff socket is not connected" }
        socket.outputStream.write(line.toByteArray(Charsets.UTF_8))
        socket.outputStream.flush()
    }

    override fun sendFileDescriptor(line: String, descriptor: FileDescriptor) {
        validateReplyLine(line)
        check(socket.isConnected) { "handoff socket is not connected" }

        // SCM_RIGHTS is attached to this exact write. The Android-owned
        // ParcelFileDescriptor must remain open until this method returns.
        socket.setFileDescriptorsForSend(arrayOf(descriptor))
        try {
            socket.outputStream.write(line.toByteArray(Charsets.UTF_8))
            socket.outputStream.flush()
        } finally {
            // Prevent an unrelated later write from accidentally inheriting
            // this TUN descriptor if the socket remains open after an error.
            socket.setFileDescriptorsForSend(emptyArray())
        }
    }

    override fun close() {
        socket.close()
    }

    private fun validateReplyLine(line: String) {
        require(line.isNotEmpty() && line.endsWith('\n')) { "reply must be newline terminated" }
        require(line.count { it == '\n' } == 1 && '\r' !in line) {
            "reply must contain exactly one LF-terminated line"
        }
        require(line.length <= LanternIpcProtocol.MAX_LINE_CHARS) { "reply exceeds line limit" }
    }

    private fun decodeUtf8(bytes: ByteArray): String {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (error: Exception) {
            throw IOException("IPC line is not valid UTF-8", error)
        }
    }
}
