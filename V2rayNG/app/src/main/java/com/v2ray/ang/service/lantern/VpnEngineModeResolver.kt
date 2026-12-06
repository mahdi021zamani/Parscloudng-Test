package com.v2ray.ang.service.lantern

/**
 * Resolves engine mode from the appropriate authority for each Android start path.
 *
 * Internal starts may carry both an intent value and a persisted session value;
 * if both exist they must agree. Sticky recovery uses the persisted session.
 * Android Always-on starts use the user's durable mode preference.
 */
object VpnEngineModeResolver {
    fun resolveInternal(intentValue: String?, persistedSessionValue: String?): VpnEngineMode {
        val intentMode = intentValue?.takeIf(String::isNotBlank)?.let(VpnEngineMode::parse)
        val persistedMode = persistedSessionValue?.takeIf(String::isNotBlank)?.let(VpnEngineMode::parse)
        require(intentMode == null || persistedMode == null || intentMode == persistedMode) {
            "VPN engine mode does not match the stored session"
        }
        return intentMode ?: persistedMode ?: VpnEngineMode.STANDARD_CORE
    }

    fun resolveSticky(persistedSessionValue: String?): VpnEngineMode =
        VpnEngineMode.parse(persistedSessionValue)

    fun resolveSystem(preferredModeValue: String?): VpnEngineMode =
        VpnEngineMode.parse(preferredModeValue)
}
