package com.teilen.app.data.storage

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import com.teilen.app.core.Server
import com.teilen.app.core.Session
import com.teilen.app.data.model.PendingOutboxItem
import com.teilen.app.network.TeilenApi
import com.teilen.app.service.TransportRouterService
import org.json.JSONArray
import java.util.UUID

/**
 * Local SQLite-backed PendingOutbox queue for outbound text/links when both
 * OFFLINE_LAN and ONLINE_CLOUD are unreachable. Preserves deterministic UUID v4
 * messageId for idempotency and auto-flushes when either channel reconnects.
 */
object OfflineOutbox {

    private const val TAG = "OfflineOutbox"
    private const val LEGACY_PREFS = "teilen_outbox"
    private const val LEGACY_KEY_ITEMS = "pending_items"
    private const val TABLE = "pending_outbox"

    @Volatile
    private var isFlushing = false

    @Volatile
    private var dbHelper: PendingOutboxDbHelper? = null

    private class PendingOutboxDbHelper(context: Context) :
        SQLiteOpenHelper(context.applicationContext, "teilen_outbox.db", null, 1) {

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS $TABLE (
                    id TEXT PRIMARY KEY,
                    text TEXT NOT NULL,
                    type TEXT NOT NULL,
                    ttl_seconds INTEGER NOT NULL,
                    created_at INTEGER NOT NULL,
                    session_id TEXT
                )
                """.trimIndent()
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            onCreate(db)
        }
    }

    @Synchronized
    private fun db(context: Context): PendingOutboxDbHelper {
        val existing = dbHelper
        if (existing != null) return existing
        val created = PendingOutboxDbHelper(context)
        dbHelper = created
        migrateLegacyPrefsIfNeeded(context, created)
        return created
    }

    private fun migrateLegacyPrefsIfNeeded(context: Context, helper: PendingOutboxDbHelper) {
        val prefs = context.getSharedPreferences(LEGACY_PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(LEGACY_KEY_ITEMS, null) ?: return
        try {
            val array = JSONArray(raw)
            val writable = helper.writableDatabase
            writable.beginTransaction()
            try {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val item = PendingOutboxItem.fromJson(obj)
                    if (item.id.isBlank()) continue
                    val cv = ContentValues().apply {
                        put("id", item.id)
                        put("text", item.text)
                        put("type", item.type)
                        put("ttl_seconds", item.ttlSeconds)
                        put("created_at", item.createdAt)
                        put("session_id", item.sessionId)
                    }
                    writable.insertWithOnConflict(TABLE, null, cv, SQLiteDatabase.CONFLICT_IGNORE)
                }
                writable.setTransactionSuccessful()
            } finally {
                writable.endTransaction()
            }
            prefs.edit().remove(LEGACY_KEY_ITEMS).apply()
            Log.i(TAG, "Migrated legacy PendingOutbox items into SQLite")
        } catch (e: Exception) {
            Log.w(TAG, "Failed migrating legacy outbox prefs: ${e.message}")
        }
    }

    @Synchronized
    fun enqueue(
        context: Context,
        text: String,
        type: String,
        ttlSeconds: Long,
        messageId: String = UUID.randomUUID().toString(),
        sessionId: String? = Session.activeSessionId(context)
    ): PendingOutboxItem {
        val item = PendingOutboxItem(
            id = messageId,
            text = text,
            type = type,
            ttlSeconds = ttlSeconds,
            createdAt = System.currentTimeMillis(),
            sessionId = sessionId
        )
        val cv = ContentValues().apply {
            put("id", item.id)
            put("text", item.text)
            put("type", item.type)
            put("ttl_seconds", item.ttlSeconds)
            put("created_at", item.createdAt)
            put("session_id", item.sessionId)
        }
        db(context).writableDatabase.insertWithOnConflict(
            TABLE, null, cv, SQLiteDatabase.CONFLICT_REPLACE
        )
        Log.i(TAG, "Enqueued pending SQLite outbox item: ${item.id}")
        return item
    }

    @Synchronized
    fun getAll(context: Context): List<PendingOutboxItem> {
        val list = mutableListOf<PendingOutboxItem>()
        val readable = db(context).readableDatabase
        readable.query(
            TABLE,
            arrayOf("id", "text", "type", "ttl_seconds", "created_at", "session_id"),
            null, null, null, null, "created_at ASC"
        ).use { cursor ->
            val idxId = cursor.getColumnIndexOrThrow("id")
            val idxText = cursor.getColumnIndexOrThrow("text")
            val idxType = cursor.getColumnIndexOrThrow("type")
            val idxTtl = cursor.getColumnIndexOrThrow("ttl_seconds")
            val idxCreated = cursor.getColumnIndexOrThrow("created_at")
            val idxSession = cursor.getColumnIndexOrThrow("session_id")
            while (cursor.moveToNext()) {
                list.add(
                    PendingOutboxItem(
                        id = cursor.getString(idxId),
                        text = cursor.getString(idxText),
                        type = cursor.getString(idxType),
                        ttlSeconds = cursor.getLong(idxTtl),
                        createdAt = cursor.getLong(idxCreated),
                        sessionId = cursor.getString(idxSession)
                    )
                )
            }
        }
        return list
    }

    @Synchronized
    fun remove(context: Context, id: String) {
        db(context).writableDatabase.delete(TABLE, "id = ?", arrayOf(id))
    }

    fun flushIfPossible(context: Context) {
        if (isFlushing) return
        val items = getAll(context)
        if (items.isEmpty()) return

        Thread {
            synchronized(this) {
                if (isFlushing) return@Thread
                isFlushing = true
            }
            try {
                for (item in items) {
                    val outcome = TransportRouterService.deliverTextBlocking(
                        context = context,
                        text = item.text,
                        itemType = item.type,
                        ttlSeconds = item.ttlSeconds,
                        sessionId = item.sessionId ?: Session.activeSessionId(context),
                        messageId = item.id,
                        enqueueIfOffline = false
                    )
                    if (outcome.delivered) {
                        remove(context, item.id)
                        Log.i(TAG, "Flushed SQLite outbox item ${item.id} via ${outcome.channelSummary}")
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error flushing SQLite outbox: ${e.message}")
            } finally {
                isFlushing = false
            }
        }.apply { name = "teilen-outbox-flush" }.start()
    }
}
