package com.jaytheeternal.tether

import android.app.NotificationManager
import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

object Workers {
    /** The 15-minute background check-in (Android's shortest repeat), kept across reboots by WorkManager. */
    fun schedule(context: Context) {
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            SyncWorker.NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build(),
        )
    }
}

class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        SyncEngine.syncNow(applicationContext)
        return Result.success()
    }

    companion object { const val NAME = "tether-sync" }
}

/** Turns Do Not Disturb back off when a timed "on" from Claude runs out. */
class DndOffWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        Commands.setFilter(applicationContext, SyncEngine.listener, NotificationManager.INTERRUPTION_FILTER_ALL)
        SyncEngine.syncNow(applicationContext)
        return Result.success()
    }

    companion object { const val NAME = "tether-dnd-off" }
}
