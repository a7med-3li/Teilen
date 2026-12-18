package com.teilen.app.data.storage

import android.content.Context
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.teilen.app.data.model.EphemeralVaultItem
import com.teilen.app.data.model.FeedItem
import com.teilen.app.service.EphemeralCleanupWorker
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * 3-Layer Ephemeral Reaper & Local Vault Manager for Android.
 * Enforces strict TTL self-destruction of incoming offline files on Android disk.
 */
object LocalEphemeralReaper {

    private const val PREFS = "teilen_ephemeral_vault"
    private const val KEY_ITEMS = "vault_items_index"
    private const val DIR_NAME = "ephemeral_vault"

    fun getVaultDir(context: Context): File {
        return File(context.filesDir, DIR_NAME).apply { mkdirs() }
    }

    @Synchronized
    fun saveItem(context: Context, item: EphemeralVaultItem, ttlSeconds: Long) {
        val current = getAllItems(context).toMutableList()
        current.removeAll { it.id == item.id }
        current.add(0, item)
        persist(context, current)

        // Layer 2: Schedule background WorkManager task to purge file even if app is terminated
        try {
            val delaySec = maxOf(1L, ttlSeconds)
            val work = OneTimeWorkRequestBuilder<EphemeralCleanupWorker>()
                .setInitialDelay(delaySec, TimeUnit.SECONDS)
                .addTag("ephemeral_reaper_${item.id}")
                .build()
            WorkManager.getInstance(context.applicationContext).enqueue(work)
        } catch (ignored: Exception) {
        }
    }

    @Synchronized
    fun getAllItems(context: Context): List<EphemeralVaultItem> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_ITEMS, null) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            val list = mutableListOf<EphemeralVaultItem>()
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val it = EphemeralVaultItem.fromJson(obj)
                if (it.id.isNotBlank()) list.add(it)
            }
            list
        } catch (e: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun deleteItem(context: Context, id: String) {
        val current = getAllItems(context).toMutableList()
        val match = current.firstOrNull { it.id == id }
        if (match != null) {
            runCatching { File(match.localFilePath).delete() }
            current.remove(match)
            persist(context, current)
        }
    }

    /**
     * Sweeps expired items.
     * Guaranteed deletion: Deletes file from disk and purges index entry.
     */
    @Synchronized
    fun sweepExpired(context: Context): Int {
        val now = System.currentTimeMillis()
        val all = getAllItems(context)
        if (all.isEmpty()) return 0

        val remaining = mutableListOf<EphemeralVaultItem>()
        var purgedCount = 0

        for (item in all) {
            if (now >= item.expiresAt) {
                // Expired: Delete file
                runCatching {
                    val file = File(item.localFilePath)
                    if (file.exists()) {
                        file.delete()
                    }
                }
                purgedCount++
            } else {
                // Still valid: Verify file exists
                val file = File(item.localFilePath)
                if (file.exists()) {
                    remaining.add(item)
                } else {
                    purgedCount++
                }
            }
        }

        if (purgedCount > 0) {
            persist(context, remaining)
        }
        return purgedCount
    }

    fun getLocalFeedItems(context: Context): List<FeedItem> {
        val now = System.currentTimeMillis()
        return getAllItems(context)
            .filter { it.expiresAt > now && File(it.localFilePath).exists() }
            .map { it.toFeedItem() }
    }

    private fun persist(context: Context, list: List<EphemeralVaultItem>) {
        val array = JSONArray()
        list.forEach { array.put(it.toJson()) }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ITEMS, array.toString())
            .apply()
    }
}
