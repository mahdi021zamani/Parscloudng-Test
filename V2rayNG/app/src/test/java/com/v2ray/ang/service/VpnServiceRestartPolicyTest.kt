package com.v2ray.ang.service

import com.v2ray.ang.service.lantern.VpnEngineMode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnServiceRestartPolicyTest {
    @Test
    fun liveStandardVpnWithOwnedInterfaceCanRestartSticky() {
        assertTrue(
            VpnServiceRestartPolicy.shouldReturnSticky(
                ownerMode = VpnEngineMode.STANDARD_CORE,
                serviceRunning = true,
                interfaceInitialized = true,
                interfaceClosed = false,
                coreRunning = true,
                stopping = false,
            )
        )
    }

    @Test
    fun setupWithoutRunningCoreCannotRestartSticky() {
        assertFalse(
            VpnServiceRestartPolicy.shouldReturnSticky(
                ownerMode = VpnEngineMode.STANDARD_CORE,
                serviceRunning = true,
                interfaceInitialized = true,
                interfaceClosed = false,
                coreRunning = false,
                stopping = false,
            )
        )
    }

    @Test
    fun missingOrClosedVpnInterfaceCannotRestartSticky() {
        assertFalse(
            VpnServiceRestartPolicy.shouldReturnSticky(
                ownerMode = VpnEngineMode.STANDARD_CORE,
                serviceRunning = true,
                interfaceInitialized = false,
                interfaceClosed = false,
                coreRunning = true,
                stopping = false,
            )
        )
        assertFalse(
            VpnServiceRestartPolicy.shouldReturnSticky(
                ownerMode = VpnEngineMode.STANDARD_CORE,
                serviceRunning = true,
                interfaceInitialized = true,
                interfaceClosed = true,
                coreRunning = true,
                stopping = false,
            )
        )
    }

    @Test
    fun teardownAndUnimplementedLanternModeCannotRestartSticky() {
        assertFalse(
            VpnServiceRestartPolicy.shouldReturnSticky(
                ownerMode = VpnEngineMode.STANDARD_CORE,
                serviceRunning = true,
                interfaceInitialized = true,
                interfaceClosed = false,
                coreRunning = true,
                stopping = true,
            )
        )
        assertFalse(
            VpnServiceRestartPolicy.shouldReturnSticky(
                ownerMode = VpnEngineMode.LANTERN,
                serviceRunning = true,
                interfaceInitialized = true,
                interfaceClosed = false,
                coreRunning = true,
                stopping = false,
            )
        )
        assertFalse(
            VpnServiceRestartPolicy.shouldReturnSticky(
                ownerMode = null,
                serviceRunning = true,
                interfaceInitialized = true,
                interfaceClosed = false,
                coreRunning = true,
                stopping = false,
            )
        )
    }
}
