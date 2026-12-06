package com.v2ray.ang.service.lantern

import java.io.File

/**
 * Exact command-line contract for the pinned MSN-GUARD 3.4.5 Radiance sidecar.
 *
 * Keep this separate from ProcessBuilder so argument order and upstream flag
 * names can be regression-tested without launching a native process.
 */
internal data class LanternSidecarLaunchConfig(
    val dataDirectory: File,
    val logDirectory: File,
    val controlAddress: String,
    val controlToken: String,
    val socksAddress: String,
    val locale: String,
) {
    init {
        require(dataDirectory.isAbsolute) { "Lantern data directory must be absolute" }
        require(logDirectory.isAbsolute) { "Lantern log directory must be absolute" }
        require(controlAddress == LOOPBACK_EPHEMERAL_CONTROL) {
            "Lantern control must bind to an ephemeral loopback port"
        }
        require(controlToken.matches(CONTROL_TOKEN_PATTERN)) {
            "Lantern control token must be 32-128 hexadecimal characters"
        }
        require(socksAddress == LOOPBACK_SOCKS_ADDRESS) {
            "Lantern SOCKS listener must bind to the configured loopback address"
        }
        require(locale.length <= 64 && '\n' !in locale && '\r' !in locale) {
            "invalid Lantern locale"
        }
    }

    fun arguments(): List<String> = buildList {
        add("--data-dir")
        add(dataDirectory.absolutePath)
        add("--log-dir")
        add(logDirectory.absolutePath)
        add("--socks-address")
        add(socksAddress)
        add("--control-socket")
        add(controlAddress)
        add("--control-token")
        add(controlToken)
        add("--locale")
        add(locale)
    }

    companion object {
        const val LOOPBACK_EPHEMERAL_CONTROL = "127.0.0.1:0"
        const val LOOPBACK_SOCKS_ADDRESS = "127.0.0.1:14986"
        private val CONTROL_TOKEN_PATTERN = Regex("[A-Fa-f0-9]{32,128}")

        fun underFilesDirectory(
            filesDirectory: File,
            controlToken: String,
            locale: String,
        ): LanternSidecarLaunchConfig {
            val root = File(filesDirectory, "lantern-radiance")
            return LanternSidecarLaunchConfig(
                dataDirectory = File(root, "data").absoluteFile,
                logDirectory = File(root, "logs").absoluteFile,
                controlAddress = LOOPBACK_EPHEMERAL_CONTROL,
                controlToken = controlToken,
                socksAddress = LOOPBACK_SOCKS_ADDRESS,
                locale = locale,
            )
        }
    }
}
