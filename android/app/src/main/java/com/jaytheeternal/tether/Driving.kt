package com.jaytheeternal.tether

import android.app.Notification
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import org.json.JSONObject

/**
 * Driving mode. In "auto" it's on while Uber Driver is online (its ongoing notification is showing)
 * or open on screen, and stays on through 10-minute gaps (a quick switch to another app, a dead zone)
 * before the shift counts as over. The user can also force it on or off in the app, and Claude can with
 * set_driving_mode. While it's on, Claude holds anything that isn't urgent and recaps the shift after.
 */
object Driving {
    /** Driver apps that start a shift. Add Lyft ("com.lyft.android.driver") or others here if wanted. */
    val DRIVER_APPS = setOf("com.ubercab.driver")
    private const val GRACE_MS = 10 * 60_000L

    fun setMode(context: Context, mode: String): Commands.Result {
        if (mode !in setOf("auto", "on", "off")) return Commands.Result(false, "Unknown driving mode.")
        Prefs(context).drivingMode = mode
        return Commands.Result(true)
    }

    /** Works out whether the user is driving now and returns what the check-in reports. */
    fun evaluate(context: Context, listener: TetherListener?): JSONObject {
        val prefs = Prefs(context)
        val now = System.currentTimeMillis()
        val mode = prefs.drivingMode
        if (mode == "auto" && driverActive(context, listener, now)) prefs.driverSeenAt = now
        val on = when (mode) {
            "on" -> true
            "off" -> false
            else -> prefs.driverSeenAt > 0 && now - prefs.driverSeenAt < GRACE_MS
        }
        if (on && !prefs.drivingOn) {
            prefs.drivingOn = true
            prefs.drivingSince = now
            prefs.drivingSource = if (mode == "on") "manual" else "uber"
        } else if (!on && prefs.drivingOn) {
            prefs.drivingOn = false
            // In auto, the shift ended when Uber Driver was last seen, not 10 minutes later.
            prefs.drivingEndedAt = if (mode == "auto" && prefs.driverSeenAt > prefs.drivingSince) prefs.driverSeenAt else now
        }
        val o = JSONObject().put("on", prefs.drivingOn).put("source", prefs.drivingSource).put("mode", mode)
        if (prefs.drivingOn) o.put("since", prefs.drivingSince) else if (prefs.drivingEndedAt > 0) o.put("endedAt", prefs.drivingEndedAt)
        return o
    }

    private fun driverActive(context: Context, listener: TetherListener?, now: Long): Boolean {
        // Online: Uber Driver keeps an ongoing notification up while it's taking trips.
        val online = runCatching {
            listener?.activeNotifications.orEmpty().any {
                it.packageName in DRIVER_APPS && (it.isOngoing || it.notification.flags and Notification.FLAG_FOREGROUND_SERVICE != 0)
            }
        }.getOrDefault(false)
        if (online) return true
        // Open on screen right now (needs Usage access).
        if (!Collectors.usageGranted(context)) return false
        val usm = context.getSystemService(UsageStatsManager::class.java)
        val events = usm.queryEvents(now - 15 * 60_000L, now)
        val e = UsageEvents.Event()
        var open = false
        while (events.hasNextEvent()) {
            events.getNextEvent(e)
            if (e.packageName !in DRIVER_APPS) continue
            when (e.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> open = true
                UsageEvents.Event.ACTIVITY_PAUSED, UsageEvents.Event.ACTIVITY_STOPPED -> open = false
            }
        }
        return open
    }
}
