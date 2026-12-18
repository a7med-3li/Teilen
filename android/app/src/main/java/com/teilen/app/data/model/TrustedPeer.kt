package com.teilen.app.data.model

import org.json.JSONObject

/**
 * Persisted record of a trusted LAN peer that has been paired offline or online.
 */
data class TrustedPeer(
    val nodeId: String,
    val desktopName: String,
    val lanToken: String,
    val masterKey: String?,
    val userId: String?,
    val lastKnownIp: String,
    val port: Int = 45890,
    val addedAt: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("nodeId", nodeId)
        put("desktopName", desktopName)
        put("lanToken", lanToken)
        put("masterKey", masterKey ?: "")
        put("userId", userId ?: "")
        put("lastKnownIp", lastKnownIp)
        put("port", port)
        put("addedAt", addedAt)
    }

    companion object {
        fun fromJson(json: JSONObject): TrustedPeer = TrustedPeer(
            nodeId = json.optString("nodeId"),
            desktopName = json.optString("desktopName", "Desktop"),
            lanToken = json.optString("lanToken"),
            masterKey = json.optString("masterKey").takeIf { it.isNotBlank() },
            userId = json.optString("userId").takeIf { it.isNotBlank() },
            lastKnownIp = json.optString("lastKnownIp"),
            port = json.optInt("port", 45890),
            addedAt = json.optLong("addedAt", System.currentTimeMillis())
        )
    }
}
