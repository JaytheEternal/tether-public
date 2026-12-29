package com.jaytheeternal.tether

import android.app.Notification
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import org.json.JSONObject

/**
 * Driving mode. In "auto" it's on while any of these says so, each with its own grace period so a
 * short gap doesn't end the shift:
 *  - Uber Driver is online (its ongoing notification) or open on screen: 10 minutes
 *  - the car's Bluetooth (picked in the app) is connected: 2 minutes
 *  - Android's Activity Recognition says the phone is in a moving vehicle: 5 minutes
 * The user can also force it on or off in the app, and Claude can with set_driving_mode. When a drive
 * ends, Tether saves where the car is; when one starts, it runs the pre-shift check.
 */
object Driving {
    /** Driver apps that start a shift. Add Lyft ("com.lyft.android.driver") or others here if wanted. */
    val DRIVER_APPS = setOf("com.ubercab.driver")
    private const val UBER_GRACE_MS = 10 * 60_000L
    private const val CAR_GRACE_MS = 2 * 60_000L
    private const val MOTION_GRACE_MS = 5 * 60_000L

    fun setMode(context: Context, mode: String): Commands.Result {
        if (mode !in setOf("auto", "on", "off")) return Commands.Result(false, "Unknown driving mode.")
        Prefs(context).drivingMode = mode
        return Commands.Result(true)
    }

    private data class Signal(val source: String, val on: Boolean, val lastSeen: Long)

    /** Works out whether the user is driving now and returns what the check-in reports. */
    fun evaluate(context: Context, listener: TetherListener?): JSONObject {
        val prefs = Prefs(context)
        val now = System.currentTimeMillis()
        val mode = prefs.drivingMode
        val signals = mutableListOf<Signal>()
        if (mode == "auto") {
            if (driverActive(context, listener, now)) prefs.driverSeenAt = now
            signals += Signal("uber", prefs.driverSeenAt > 0 && now - prefs.driverSeenAt < UBER_GRACE_MS, prefs.driverSeenAt)
            if (prefs.carAddress.isNotBlank()) {
                val seen = if (prefs.carConnected) now else prefs.carConnectedAt
                signals += Signal("car", prefs.carConnected || (prefs.carConnectedAt > 0 && now - prefs.carConnectedAt < CAR_GRACE_MS), seen)
            }
            if (prefs.motionDriving) {
                val seen = if (prefs.inVehicle) now else prefs.inVehicleAt
                signals += Signal("motion", prefs.inVehicle || (prefs.inVehicleAt > 0 && now - prefs.inVehicleAt < MOTION_GRACE_MS), seen)
            }
        }
        val active = signals.filter { it.on }
        val on = when (mode) {
            "on" -> true
            "off" -> false
            else -> active.isNotEmpty()
        }
        if (on) {
            // Uber counts first, then the car, then motion, so the shift log says what really started it.
            val source = if (mode == "on") "manual" else active.minByOrNull { listOf("uber", "car", "motion").indexOf(it.source) }!!.source
            if (!prefs.drivingOn) {
                prefs.drivingOn = true
                prefs.drivingSince = now
                prefs.drivingSource = source
                if (prefs.preShiftCheck) runCatching { prefs.preShift = Shift.preShift(context).toString() }
            } else if (source == "uber" && prefs.drivingSource != "uber") {
                prefs.drivingSource = source
            }
        } else if (prefs.drivingOn) {
            prefs.drivingOn = false
            // In auto, the drive ended when it was last seen, not after the grace period.
            val last = signals.maxOfOrNull { it.lastSeen } ?: 0
            prefs.drivingEndedAt = if (mode == "auto" && last > prefs.drivingSince) last else now
            if (prefs.rememberParking) runCatching { Shift.captureParking(context) }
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
