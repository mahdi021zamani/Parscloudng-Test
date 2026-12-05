package com.v2ray.ang.service.lantern

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class VpnEngineModeResolverTest {
    @Test
    fun internalStartUsesMatchingIntentAndPersistedMode() {
        assertEquals(
            VpnEngineMode.LANTERN,
            VpnEngineModeResolver.resolveInternal("lantern", "lantern"),
        )
    }

    @Test
    fun internalStartCanRecoverModeFromSessionStorage() {
        assertEquals(
            VpnEngineMode.LANTERN,
            VpnEngineModeResolver.resolveInternal(null, "lantern"),
        )
    }

    @Test
    fun internalStartDefaultsLegacySessionToStandardCore() {
        assertEquals(
            VpnEngineMode.STANDARD_CORE,
            VpnEngineModeResolver.resolveInternal(null, null),
        )
    }

    @Test
    fun mismatchedIntentAndPersistedModeAreRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            VpnEngineModeResolver.resolveInternal("standard-core", "lantern")
        }
    }

    @Test
    fun stickyRecoveryUsesPersistedMode() {
        assertEquals(
            VpnEngineMode.LANTERN,
            VpnEngineModeResolver.resolveSticky("lantern"),
        )
    }

    @Test
    fun systemStartUsesDurablePreference() {
        assertEquals(
            VpnEngineMode.LANTERN,
            VpnEngineModeResolver.resolveSystem("lantern"),
        )
    }
}
