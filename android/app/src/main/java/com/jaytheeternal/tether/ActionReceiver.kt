package com.jaytheeternal.tether

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Buttons on Tether's notifications, and its timed jobs (stream mode on and off, ringing's end). Not exported. */
class ActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            STOP_RING -> Sound.stopRing(context)
            COPY -> {
                Notify.copy(context, intent.getStringExtra("text").orEmpty())
                context.getSystemService(NotificationManager::class.java).cancel(intent.getIntExtra("id", 0))
            }
            STREAM_END -> Sound.streamOff(context)
            STREAM_SCHEDULED_START -> {
                val prefs = Prefs(context)
                if (prefs.streamScheduleOn) {
                    val len = (prefs.streamEndMin - prefs.streamStartMin).mod(1440).coerceAtLeast(5)
                    Sound.streamOn(context, len)
                }
                Sound.scheduleNightly(context)
            }
            LOST_OFF -> {
                Prefs(context).lostMode = false
                TetherService.refresh(context)
                SyncEngine.syncAsync(context)
            }
        }
    }

    companion object {
        const val STOP_RING = "com.jaytheeternal.tether.STOP_RING"
        const val COPY = "com.jaytheeternal.tether.COPY"
        const val STREAM_END = "com.jaytheeternal.tether.STREAM_END"
        const val STREAM_SCHEDULED_START = "com.jaytheeternal.tether.STREAM_START"
        const val LOST_OFF = "com.jaytheeternal.tether.LOST_OFF"
    }
}
