package com.v2ray.ang.service

import com.v2ray.ang.service.lantern.VpnEngineMode

/**
 * Pure policy for Android START_STICKY eligibility.
 *
 * The standard core path is recoverable only after both the native core and
 * the service-owned VPN descriptor are live. Other modes need their own
 * explicit resource-recovery contract before they can opt in.
 */
internal object VpnServiceRestartPolicy {
    fun shouldReturnSticky(
        ownerMode: VpnEngineMode?,
        serviceRunning: Boolean,
        interfaceInitialized: Boolean,
        interfaceClosed: Boolean,
        coreRunning: Boolean,
        stopping: Boolean,
    ): Boolean =
        ownerMode == VpnEngineMode.STANDARD_CORE &&
            serviceRunning &&
            interfaceInitialized &&
            !interfaceClosed &&
            coreRunning &&
            !stopping
}
