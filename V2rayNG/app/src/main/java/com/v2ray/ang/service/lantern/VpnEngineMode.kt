package com.v2ray.ang.service.lantern

/**
 * Selects the connection lifecycle used by one VPN service session.
 *
 * STANDARD_CORE retains the existing Xray/Aether + HEV path. LANTERN is a
 * mutually exclusive Radiance sidecar path and must never fall through to it.
 */
enum class VpnEngineMode(val wireValue: String) {
    STANDARD_CORE("standard-core"),
    LANTERN("lantern");

    /** Both modes now have separate, mutually exclusive service lifecycles. */
    val hasRuntimeImplementation: Boolean
        get() = this == STANDARD_CORE || this == LANTERN

    companion object {
        /**
         * Missing values are legacy sessions and therefore use the existing path.
         * Unknown explicit values fail closed instead of silently selecting a core.
         */
        fun parse(value: String?): VpnEngineMode = when (value) {
            null, "", STANDARD_CORE.wireValue -> STANDARD_CORE
            LANTERN.wireValue -> LANTERN
            else -> throw IllegalArgumentException("Unsupported VPN engine mode")
        }
    }
}
