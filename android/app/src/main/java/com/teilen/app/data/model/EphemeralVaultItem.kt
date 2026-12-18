package com.teilen.app.data.model

import org.json.JSONObject
import java.time.Instant

/**
 * Metadata descriptor for an ephemeral item stored locally in the vault cache.
 */
data class EphemeralVaultItem(
    val id: String,
    val type: String,
    val fileName: String,
    val localFilePath: String,
    val sizeBytes: Long,
    val createdAt: Long,
    val expiresAt: Long
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("type", type)
        put("fileName", fileName)
        put("localFilePath", localFilePath)
        put("sizeBytes", sizeBytes)
        put("createdAt", createdAt)
        put("expiresAt", expiresAt)
    }

    fun toFeedItem(): FeedItem {
        return FeedItem(
            id = id,
            type = type,
            content = fileName,
            mimeType = null,
            sizeBytes = sizeBytes,
            createdAt = Instant.ofEpochMilli(createdAt),
            expiresAt = Instant.ofEpochMilli(expiresAt),
            sessionId = null,
            blobPath = null
        )
    }

    companion object {
        fun fromJson(json: JSONObject): EphemeralVaultItem = EphemeralVaultItem(
            id = json.optString("id"),
            type = json.optString("type", "FILE"),
            fileName = json.optString("fileName", "file"),
            localFilePath = json.optString("localFilePath"),
            sizeBytes = json.optLong("sizeBytes", 0L),
            createdAt = json.optLong("createdAt", System.currentTimeMillis()),
            expiresAt = json.optLong("expiresAt", System.currentTimeMillis() + 3600_000L)
        )
    }
}
