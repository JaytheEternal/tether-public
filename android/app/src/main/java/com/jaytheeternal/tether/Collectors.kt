package com.jaytheeternal.tether

import android.Manifest
import android.app.AlarmManager
import android.app.AppOpsManager
import android.app.NotificationManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.Executors
import java.util.function.Consumer

/** Reads what the phone knows about itself: battery, Do Not Disturb, alarms, permissions, location, screen time. */
object Collectors {

    fun label(context: Context, pkg: String): String = try {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    } catch (_: PackageManager.NameNotFoundException) {
        pkg
    }

    fun permissions(context: Context): JSONObject {
        val nm = context.getSystemService(NotificationManager::class.java)
        return JSONObject()
            .put("notifications", NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName))
            .put("location", granted(context, Manifest.permission.ACCESS_COARSE_LOCATION))
            .put("backgroundLocation", granted(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION))
            .put("usage", usageGranted(context))
            .put("doNotDisturb", nm.isNotificationPolicyAccessGranted)
            .put("openClockApp", Settings.canDrawOverlays(context))
            .put("postNotifications", Build.VERSION.SDK_INT < 33 || granted(context, Manifest.permission.POST_NOTIFICATIONS))
            .put("callLog", granted(context, Manifest.permission.READ_CALL_LOG))
            .put("preciseLocation", granted(context, Manifest.permission.ACCESS_FINE_LOCATION))
            .put("motion", Motion.allowed(context))
            .put("bluetooth", Motion.bluetoothAllowed(context))
            .put("microphone", WakeWord.micAllowed(context))
            .put("battery", context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName))
            .put("exactAlarms", Build.VERSION.SDK_INT < 31 || context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms())
            .put("fullScreenAlarms", Alarms.fullScreen(context))
    }

    private fun granted(context: Context, perm: String) =
        ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED

    fun usageGranted(context: Context): Boolean {
        val ops = context.getSystemService(AppOpsManager::class.java)
        return ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName) == AppOpsManager.MODE_ALLOWED
    }

    fun device(context: Context, listenerOn: Boolean): JSONObject {
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val temp = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val nm = context.getSystemService(NotificationManager::class.java)
        val dnd = when (nm.currentInterruptionFilter) {
            NotificationManager.INTERRUPTION_FILTER_ALL -> "off"
            NotificationManager.INTERRUPTION_FILTER_PRIORITY -> "priority"
            NotificationManager.INTERRUPTION_FILTER_ALARMS -> "alarms"
            NotificationManager.INTERRUPTION_FILTER_NONE -> "silent"
            else -> "unknown"
        }
        val next = context.getSystemService(AlarmManager::class.java).nextAlarmClock?.triggerTime
        val o = JSONObject()
            .put("appVersion", BuildConfig.VERSION_NAME)
            .put("charging", status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL)
            .put("dnd", dnd)
            .put("nextAlarm", next ?: JSONObject.NULL)
            .put("listener", listenerOn)
            .put("permissions", permissions(context))
        if (level >= 0) o.put("battery", Math.round(level * 100f / scale))
        if (temp != Int.MIN_VALUE) o.put("batteryTempC", temp / 10.0)
        return o
    }

    // ---------- location ----------

    /**
     * The newest rough location the phone already has, or null. Asks for a fresh one in the
     * background when the newest is over 20 minutes old, so the next check-in has it.
     */
    fun location(context: Context): JSONObject? {
        if (!granted(context, Manifest.permission.ACCESS_COARSE_LOCATION)) return null
        val lm = context.getSystemService(LocationManager::class.java)
        val providers = buildList {
            if (Build.VERSION.SDK_INT >= 31) add(LocationManager.FUSED_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER); add(LocationManager.PASSIVE_PROVIDER)
        }.filter { runCatching { lm.isProviderEnabled(it) }.getOrDefault(it == LocationManager.PASSIVE_PROVIDER) }
        val best: Location? = try {
            providers.mapNotNull { lm.getLastKnownLocation(it) }.maxByOrNull { it.time }
        } catch (_: SecurityException) {
            null
        }
        if ((best == null || System.currentTimeMillis() - best.time > 20 * 60_000) && Build.VERSION.SDK_INT >= 30) {
            val provider = providers.firstOrNull { it != LocationManager.PASSIVE_PROVIDER }
            if (provider != null) try {
                lm.getCurrentLocation(provider, null, Executors.newSingleThreadExecutor(), Consumer { })
            } catch (_: SecurityException) { }
        }
        best ?: return null
        val o = JSONObject()
            // Rounded to about 1 km here as well as on the server.
            .put("lat", Math.round(best.latitude * 100) / 100.0)
            .put("lon", Math.round(best.longitude * 100) / 100.0)
            .put("accuracyM", best.accuracy.toDouble())
            .put("at", best.time)
        place(context, best)?.let { o.put("place", it) }
        return o
    }

    @Suppress("DEPRECATION")
    private fun place(context: Context, loc: Location): String? = try {
        if (!Geocoder.isPresent()) null
        else Geocoder(context, Locale.US).getFromLocation(loc.latitude, loc.longitude, 1)?.firstOrNull()?.let { a ->
            listOfNotNull(a.subLocality ?: a.locality, a.adminArea).distinct().joinToString(", ").ifBlank { null }
        }
    } catch (_: Exception) {
        null
    }

    // ---------- screen time ----------

    /** Today's screen time from Android's own usage stats: total, unlocks, and top 15 apps by minutes. */
    fun usage(context: Context): JSONObject? {
        if (!usageGranted(context)) return null
        val usm = context.getSystemService(UsageStatsManager::class.java)
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val start = today.atStartOfDay(zone).toInstant().toEpochMilli()
        val end = System.currentTimeMillis()

        // Foreground time per app from resume/pause events, clipped to today.
        val fg = HashMap<String, Long>()
        val openSince = HashMap<String, Long>()
        var unlocks = 0
        // Starts a few hours before midnight so an app already open at midnight is counted from midnight on.
        val events = usm.queryEvents(start - 6 * 3600_000L, end)
        val e = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(e)
            when (e.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> openSince.putIfAbsent(e.packageName, e.timeStamp)
                UsageEvents.Event.ACTIVITY_PAUSED, UsageEvents.Event.ACTIVITY_STOPPED -> openSince.remove(e.packageName)?.let {
                    val from = maxOf(it, start)
                    if (e.timeStamp > from) fg[e.packageName] = (fg[e.packageName] ?: 0) + (e.timeStamp - from)
                }
                UsageEvents.Event.KEYGUARD_HIDDEN -> if (e.timeStamp >= start) unlocks++
            }
        }
        openSince.forEach { (pkg, t) -> fg[pkg] = (fg[pkg] ?: 0) + (end - maxOf(t, start)) }

        val home = context.packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
            .map { it.activityInfo.packageName }.toSet()
        val skip = home + setOf(context.packageName, "com.android.systemui")
        val apps = fg.filterKeys { it !in skip }.mapValues { it.value / 60_000 }.filterValues { it >= 1 }
        val arr = JSONArray()
        apps.entries.sortedByDescending { it.value }.take(15).forEach { arr.put(JSONObject().put("app", label(context, it.key)).put("min", it.value)) }
        return JSONObject()
            .put("day", today.toString())
            .put("totalMin", apps.values.sum())
            .put("unlocks", unlocks)
            .put("apps", arr)
    }
}
