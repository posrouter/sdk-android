package com.posrouter

/**
 * State of the direct POS↔terminal USB link ([POSRouterConfig.usbLink]).
 * [peerTerminalId] is the TID the other end announced; pay/refund use USB only when it equals this
 * device's configured lane, otherwise they stay on NATS.
 */
data class UsbLinkStatus(
    val enabled: Boolean,
    /** "host" (POS) or "accessory" (terminal); null when disabled. */
    val role: String?,
    val connected: Boolean,
    val peerTerminalId: String?,
    /** True when connected and the peer serves this device's own acquirer/MID/TID lane. */
    val servesThisLane: Boolean,
    /** Peer terminal offers to relay this POS's server traffic over its own internet. */
    val tunnelAvailable: Boolean,
    /** Human-readable status line for settings screens. */
    val detail: String
)
