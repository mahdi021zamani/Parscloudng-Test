package com.v2ray.ang.service.lantern

import org.junit.Assert.assertEquals
import org.junit.Test

class VpnEngineModeTest {
    @Test
    fun missingOrEmptyModeKeepsLegacyStandardPath() {
        assertEquals(VpnEngineMode.STANDARD_CORE, VpnEngineMode.parse(null))
        assertEquals(VpnEngineMode.STANDARD_CORE, VpnEngineMode.parse(""))
        assertEquals(VpnEngineMode.STANDARD_CORE, VpnEngineMode.parse("standard-core"))
    }

    @Test
    fun explicitLanternModeIsRecognized() {
        assertEquals(VpnEngineMode.LANTERN, VpnEngineMode.parse("lantern"))
    }

    @Test
    fun onlyStandardModeUsesTheExistingRuntimeUntilLanternIsIntegrated() {
        assertEquals(true, VpnEngineMode.STANDARD_CORE.hasRuntimeImplementation)
        assertEquals(false, VpnEngineMode.LANTERN.hasRuntimeImplementation)
    }

    @Test
    fun unknownExplicitModeFailsClosed() {
        try {
            VpnEngineMode.parse("unknown-engine")
        } catch (_: IllegalArgumentException) {
            return
        }
        throw AssertionError("Unknown explicit engine modes must be rejected")
    }
}
