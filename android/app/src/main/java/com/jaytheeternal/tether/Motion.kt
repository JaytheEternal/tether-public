package com.jaytheeternal.tether

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.google.android.gms.location.ActivityRecognition
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.ActivityTransitionRequest
import com.google.android.gms.location.ActivityTransitionResult
import com.google.android.gms.location.DetectedActivity

/**
 * The two backups to Uber Driver for spotting a drive: Android's Activity Recognition (in a vehicle
 * or not), and the car's own Bluetooth connecting. Both only flip a flag and start a check-in;
 * Driving.evaluate decides.
 */
object Motion {
    fun allowed(context: Context) = Build.VERSION.SDK_INT < 29 ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED

    private fun pending(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context, 7,
        Intent(context, MotionReceiver::class.java),
        // Google Play services adds the result to this intent, so it has to be mutable.
        PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0),
    )

    /** Called when the app opens, after boot, and when the setting changes. Safe to call again. */
    @SuppressLint("MissingPermission")
    fun register(context: Context) {
        val app = context.applicationContext
        val prefs = Prefs(app)
        val client = ActivityRecognition.getClient(app)
        if (!prefs.motionDriving || !allowed(app)) {
            runCatching { client.removeActivityTransitionUpdates(pending(app)) }
            if (prefs.inVehicle) prefs.inVehicle = false
            return
        }
        val transitions = listOf(ActivityTransition.ACTIVITY_TRANSITION_ENTER, ActivityTransition.ACTIVITY_TRANSITION_EXIT).map {
            ActivityTransition.Builder().setActivityType(DetectedActivity.IN_VEHICLE).setActivityTransition(it).build()
        }
        runCatching { client.requestActivityTransitionUpdates(ActivityTransitionRequest(transitions), pending(app)) }
    }

    fun bluetoothAllowed(context: Context) = Build.VERSION.SDK_INT < 31 ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    /** Paired Bluetooth devices, address to name, for picking the car. */
    @SuppressLint("MissingPermission")
    fun pairedDevices(context: Context): Map<String, String> {
        if (!bluetoothAllowed(context)) return emptyMap()
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return emptyMap()
        return runCatching { adapter.bondedDevices.associate { it.address to (it.name ?: it.address) } }.getOrDefault(emptyMap())
    }
}

class MotionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!ActivityTransitionResult.hasResult(intent)) return
        val result = ActivityTransitionResult.extractResult(intent) ?: return
        val last = result.transitionEvents.lastOrNull { it.activityType == DetectedActivity.IN_VEHICLE } ?: return
        val prefs = Prefs(context)
        val inVehicle = last.transitionType == ActivityTransition.ACTIVITY_TRANSITION_ENTER
        if (inVehicle == prefs.inVehicle) return
        prefs.inVehicle = inVehicle
        val done = goAsync()
        SyncEngine.syncAsync(context) { done.finish() }
    }
}

/** The car's Bluetooth connecting or dropping. ACL broadcasts may be received by a manifest receiver. */
class CarReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val prefs = Prefs(context)
        if (prefs.carAddress.isBlank()) return
        val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        if (device == null || !device.address.equals(prefs.carAddress, ignoreCase = true)) return
        val connected = when (intent.action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> true
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> false
            else -> return
        }
        if (connected == prefs.carConnected) return
        prefs.carConnected = connected
        val done = goAsync()
        SyncEngine.syncAsync(context) { done.finish() }
    }
}
