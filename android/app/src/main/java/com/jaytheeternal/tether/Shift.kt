package com.jaytheeternal.tether

import android.annotation.SuppressLint
import android.Manifest
import android.app.Notification
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Build
import android.provider.Settings
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Consumer

/** What happens at the edges of a drive: the pre-shift check when it starts, the parking spot when it ends. */
object Shift {
    private const val PRESHIFT_ID = 4102
    private const val LOW_BATTERY = 30

    /** Checks battery and mobile data when driving starts, and leaves a notification if something's off. */
    fun preShift(context: Context): JSONObject {
        val problems = mutableListOf<String>()
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        if (level >= 0) {
            val pct = Math.round(level * 100f / scale)
            if (pct < LOW_BATTERY && !charging) problems += "battery at $pct% and not charging"
        }
        if (Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1) {
            problems += "airplane mode is on"
        } else {
            // Needs ACCESS_NETWORK_STATE or READ_BASIC_PHONE_STATE, both declared and granted at install;
            // runCatching covers phones that still refuse.
            @SuppressLint("MissingPermission")
            val data = runCatching { context.getSystemService(TelephonyManager::class.java).isDataEnabled }.getOrNull()
            if (data == false) problems += "mobile data is off"
        }
        val lm = context.getSystemService(LocationManager::class.java)
        if (Build.VERSION.SDK_INT >= 28 && !lm.isLocationEnabled) problems += "location is off"
        if (problems.isNotEmpty()) {
            Notify.post(
                context, PRESHIFT_ID,
                Notification.Builder(context, Notify.TETHER)
                    .setSmallIcon(R.drawable.ic_stat_tether)
                    .setContentTitle("Before you drive")
                    .setContentText(problems.joinToString("; ").replaceFirstChar { it.uppercase() })
                    .setAutoCancel(true)
                    .build(),
            )
        }
        return JSONObject().put("at", System.currentTimeMillis()).put("problems", JSONArray(problems))
    }

    /**
     * Saves where the car is as a drive ends, precise this time (rough location stays rough). Sent once
     * with the next check-in. Waits up to 20 seconds for a fresh fix, then falls back to one from the
     * last 5 minutes. Runs on the check-in thread, never the main one.
     */
    fun captureParking(context: Context) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        val lm = context.getSystemService(LocationManager::class.java)
        var loc: Location? = null
        if (Build.VERSION.SDK_INT >= 30) {
            val provider = if (Build.VERSION.SDK_INT >= 31 && lm.isProviderEnabled(LocationManager.FUSED_PROVIDER)) LocationManager.FUSED_PROVIDER
            else if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) LocationManager.GPS_PROVIDER
            else null
            if (provider != null) {
                val got = AtomicReference<Location?>()
                val done = CountDownLatch(1)
                val exec = Executors.newSingleThreadExecutor()
                try {
                    lm.getCurrentLocation(provider, null, exec, Consumer { got.set(it); done.countDown() })
                    done.await(20, TimeUnit.SECONDS)
                } catch (_: SecurityException) {
                } finally {
                    exec.shutdown()
                }
                loc = got.get()
            }
        }
        if (loc == null) {
            loc = try {
                listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
                    .mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }
                    .filter { System.currentTimeMillis() - it.time < 5 * 60_000 }
                    .minByOrNull { it.accuracy }
            } catch (_: SecurityException) {
                null
            }
        }
        val l = loc ?: return
        Prefs(context).pendingParked = JSONObject()
            .put("lat", l.latitude)
            .put("lon", l.longitude)
            .put("accuracyM", l.accuracy.toDouble())
            .put("at", l.time)
            .toString()
    }
}
