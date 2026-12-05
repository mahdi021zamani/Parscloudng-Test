package com.v2ray.ang.service.lantern

/**
 * Strict line codec for the private Radiance <-> Android handoff socket.
 *
 * This class only validates/framing text. The transport must use recvmsg/sendmsg
 * for the response that carries SCM_RIGHTS; a buffered Reader/Writer is not
 * sufficient for descriptor-bearing messages.
 */
internal object LanternIpcProtocol {
    private const val OPEN_PREFIX = "OPEN "
    const val MAX_LINE_CHARS = LanternTunRequestParser.MAX_PAYLOAD_CHARS + OPEN_PREFIX.length + 1
    private const val OK_PREFIX = "OK "
    private const val ERROR_PREFIX = "ERR "
    private val errorToken = Regex("[A-Z0-9_]{1,96}")

    sealed interface SidecarMessage {
        data class Open(val tunOptionsJson: String) : SidecarMessage
    }

    sealed interface AndroidReply {
        data class Ok(val diagnosticFd: Int) : AndroidReply
        data class Error(val code: String) : AndroidReply
    }

    fun parseSidecarLine(line: String): SidecarMessage.Open {
        val normalized = normalizeLine(line)
        require(normalized.startsWith(OPEN_PREFIX)) { "unexpected sidecar message" }
        val payload = normalized.substring(OPEN_PREFIX.length)
        require(payload.isNotBlank()) { "empty OPEN payload" }
        require(payload.length <= LanternTunRequestParser.MAX_PAYLOAD_CHARS) {
            "OPEN payload exceeds limit"
        }
        // Validate JSON and all engine TUN fields before a caller can build a TUN.
        LanternTunRequestParser.parse(payload)
        return SidecarMessage.Open(payload)
    }

    fun encodeOk(diagnosticFd: Int): String {
        require(diagnosticFd >= 0) { "file descriptor must be non-negative" }
        return "$OK_PREFIX$diagnosticFd\n"
    }

    fun encodeError(code: String): String {
        require(errorToken.matches(code)) { "error code must be a short uppercase token" }
        return "$ERROR_PREFIX$code\n"
    }

    fun parseAndroidReplyLine(line: String): AndroidReply {
        val normalized = normalizeLine(line)
        if (normalized.startsWith(OK_PREFIX)) {
            val fd = normalized.substring(OK_PREFIX.length)
            require(fd.isNotEmpty() && fd.all(Char::isDigit)) { "malformed OK descriptor" }
            val parsed = fd.toIntOrNull() ?: throw IllegalArgumentException("descriptor is out of range")
            return AndroidReply.Ok(parsed)
        }
        if (normalized.startsWith(ERROR_PREFIX)) {
            val code = normalized.substring(ERROR_PREFIX.length)
            require(errorToken.matches(code)) { "malformed ERR code" }
            return AndroidReply.Error(code)
        }
        throw IllegalArgumentException("unexpected Android reply")
    }

    private fun normalizeLine(line: String): String {
        require(line.isNotEmpty()) { "empty IPC line" }
        require(line.length <= MAX_LINE_CHARS) { "IPC line exceeds limit" }
        require('\n' !in line.dropLast(1) && '\r' !in line) { "IPC message must be one line" }
        return if (line.endsWith("\n")) line.dropLast(1) else line
    }
}
