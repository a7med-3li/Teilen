package com.teilen.app.data.model

import android.net.Network
import org.json.JSONObject

/**
 * Reachable direct local network endpoint for a paired peer.
 * Holds an optional Android [Network] instance (e.g. WifiNetworkSpecifier local link) so
 * sockets bind strictly to the local interface without disrupting cellular mobile data.
 */
data class LanEndpoint(
    val host: String,
    val port: Int,
    val boundNetwork: Network? = null,
    val lastHeartbeatMs: Long = System.currentTimeMillis(),
    val lanToken: String? = null,
    val clientFingerprint: String? = null,
    val isHotspotLink: Boolean = false
)

/**
 * Live connectivity profile for a paired peer across offline LAN and online Cloud channels.
 */
data class PeerChannels(
    val deviceId: String,
    val deviceName: String,
    val offlineEndpoint: LanEndpoint?, // host, port, bound Network?, lastHeartbeatMs
    val onlineConnected: Boolean
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("deviceId", deviceId)
        put("deviceName", deviceName)
        put("onlineConnected", onlineConnected)
        offlineEndpoint?.let { ep ->
            put("host", ep.host)
            put("port", ep.port)
            put("lastHeartbeatMs", ep.lastHeartbeatMs)
            put("lanToken", ep.lanToken ?: "")
            put("clientFingerprint", ep.clientFingerprint ?: "")
            put("isHotspotLink", ep.isHotspotLink)
        }
    }

    companion object {
        fun fromJson(json: JSONObject): PeerChannels {
            val host = json.optString("host").takeIf { it.isNotBlank() }
            val ep = if (host != null) {
                LanEndpoint(
                    host = host,
                    port = json.optInt("port", 45890),
                    boundNetwork = null,
                    lastHeartbeatMs = json.optLong("lastHeartbeatMs", 0L),
                    lanToken = json.optString("lanToken").takeIf { it.isNotBlank() },
                    clientFingerprint = json.optString("clientFingerprint").takeIf { it.isNotBlank() },
                    isHotspotLink = json.optBoolean("isHotspotLink", false)
                )
            } else null

            return PeerChannels(
                deviceId = json.optString("deviceId"),
                deviceName = json.optString("deviceName", "Teilen Peer"),
                offlineEndpoint = ep,
                onlineConnected = json.optBoolean("onlineConnected", false)
            )
        }
    }
}

/**
 * Represents a > 30 MB Direct LAN transfer paused mid-stream because the offline link dropped.
 * Preserves exact byte/chunk offset so it resumes seamlessly when the offline link returns.
 */
data class PausedLanTransfer(
    val uploadId: String,
    val messageId: String,
    val targetDeviceId: String,
    val targetDeviceName: String,
    val fileName: String,
    val mimeType: String,
    val uriString: String?,
    val totalBytes: Long,
    val bytesUploaded: Long,
    val ttlSeconds: Long,
    val sessionId: String?,
    val reason: String = "Offline link lost — reconnect to resume",
    val updatedAtMs: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("uploadId", uploadId)
        put("messageId", messageId)
        put("targetDeviceId", targetDeviceId)
        put("targetDeviceName", targetDeviceName)
        put("fileName", fileName)
        put("mimeType", mimeType)
        put("uriString", uriString ?: "")
        put("totalBytes", totalBytes)
        put("bytesUploaded", bytesUploaded)
        put("ttlSeconds", ttlSeconds)
        put("sessionId", sessionId ?: "")
        put("reason", reason)
        put("updatedAtMs", updatedAtMs)
    }

    companion object {
        fun fromJson(json: JSONObject): PausedLanTransfer = PausedLanTransfer(
            uploadId = json.optString("uploadId"),
            messageId = json.optString("messageId"),
            targetDeviceId = json.optString("targetDeviceId"),
            targetDeviceName = json.optString("targetDeviceName", "Peer"),
            fileName = json.optString("fileName", "file"),
            mimeType = json.optString("mimeType", "application/octet-stream"),
            uriString = json.optString("uriString").takeIf { it.isNotBlank() },
            totalBytes = json.optLong("totalBytes", 0L),
            bytesUploaded = json.optLong("bytesUploaded", 0L),
            ttlSeconds = json.optLong("ttlSeconds", 3600L),
            sessionId = json.optString("sessionId").takeIf { it.isNotBlank() },
            reason = json.optString("reason", "Offline link lost — reconnect to resume"),
            updatedAtMs = json.optLong("updatedAtMs", System.currentTimeMillis())
        )
    }
}
