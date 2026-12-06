package com.v2ray.ang.contracts

import android.app.Service
import android.net.Network

interface ServiceControl {
    /** Stable identity of the service session currently owned by this service instance. */
    val serviceSessionId: Long
        get() = 0L

    /** True when a non-Xray engine owns a fully connected VPN session. */
    val isServiceRunning: Boolean
        get() = false

    /** True while a non-Xray VPN engine is still establishing its session. */
    val isServiceConnecting: Boolean
        get() = false

    /**
     * Gets the service instance.
     * @return The service instance.
     */
    fun getService(): Service

    /**
     * Starts the service.
     */
    fun startService()

    /**
     * Stops the service.
     */
    fun stopService()

    /**
     * Stops only the session identified by the caller. Implementations that do not
     * support session ownership retain the legacy stop behavior.
     */
    fun stopService(sessionId: Long?) {
        stopService()
    }

    /**
     * Protects the VPN socket.
     * @param socket The socket to protect.
     * @return True if the socket is protected, false otherwise.
     */
    fun vpnProtect(socket: Int): Boolean

    /**
     * Declares the networks the tunnel runs on top of.
     * Only meaningful for the VPN service, the other run modes have no interface to report.
     *
     * @param networks The upstream networks, null to let the system pick.
     * @return True if the networks were accepted.
     */
    fun setUnderlyingNetworks(networks: Array<Network>?): Boolean = false
}
