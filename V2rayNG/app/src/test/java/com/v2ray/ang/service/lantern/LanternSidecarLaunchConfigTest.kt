package com.v2ray.ang.service.lantern

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LanternSidecarLaunchConfigTest {
    private val token = "0123456789abcdef0123456789abcdef"

    @Test
    fun usesExactPinnedUpstreamFlagNamesAndLoopbackBindings() {
        val config = LanternSidecarLaunchConfig.underFilesDirectory(
            filesDirectory = File("/data/user/0/com.parscloud.vpn/files"),
            controlToken = token,
            locale = "fa-IR",
        )

        assertEquals(
            listOf(
                "--data-dir", "/data/user/0/com.parscloud.vpn/files/lantern-radiance/data",
                "--log-dir", "/data/user/0/com.parscloud.vpn/files/lantern-radiance/logs",
                "--socks-address", "127.0.0.1:14986",
                "--control-socket", "127.0.0.1:0",
                "--control-token", token,
                "--locale", "fa-IR",
            ),
            config.arguments(),
        )
        assertTrue(config.arguments().none { it == "--logs-dir" })
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNonLoopbackControlBinding() {
        LanternSidecarLaunchConfig(
            dataDirectory = File("/data/data/app/data"),
            logDirectory = File("/data/data/app/logs"),
            controlAddress = "0.0.0.0:0",
            controlToken = token,
            socksAddress = LanternSidecarLaunchConfig.LOOPBACK_SOCKS_ADDRESS,
            locale = "en",
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsWeakOrMalformedControlToken() {
        LanternSidecarLaunchConfig(
            dataDirectory = File("/data/data/app/data"),
            logDirectory = File("/data/data/app/logs"),
            controlAddress = LanternSidecarLaunchConfig.LOOPBACK_EPHEMERAL_CONTROL,
            controlToken = "short",
            socksAddress = LanternSidecarLaunchConfig.LOOPBACK_SOCKS_ADDRESS,
            locale = "en",
        )
    }
}
