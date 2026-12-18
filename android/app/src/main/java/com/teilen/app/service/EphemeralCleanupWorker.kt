package com.teilen.app.service

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.teilen.app.data.storage.LocalEphemeralReaper

/**
 * WorkManager Background Ephemeral Cleanup Worker (Layer 2).
 * Wakes up in the background to purge expired files even when the app is completely terminated.
 */
class EphemeralCleanupWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        return try {
            LocalEphemeralReaper.sweepExpired(applicationContext)
            Result.success()
        } catch (e: Exception) {
            Result.failure()
        }
    }
}
