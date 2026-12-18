package com.teilen.app.data.model

/**
 * Represents a peer device discovered on the local Wi-Fi network via mDNS.
 */
data class LanPeer(
    val nodeId: String,
    val deviceName: String,
    val platform: String,
    val hostAddress: String,
    val port: Int,
    val fingerprint: String,
    val isPaired: Boolean = false,
    val lastSeen: Long = System.currentTimeMillis(),
    val userCode: String? = null
)
