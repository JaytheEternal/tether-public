package com.jaytheeternal.tether

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import org.json.JSONObject
import java.util.Calendar

/** Find my phone, the ringer, volumes, and stream mode. */
object Sound {
    private const val RING_ID = 4101
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var player: MediaPlayer? = null
    @Volatile private var ringSaved: JSONObject? = null
    @Volatile private var appContext: Context? = null
    private val stopper = Runnable { appContext?.let { stopRing(it) } }

    val ringing: Boolean get() = player != null

    private val STREAMS = linkedMapOf(
        "ring" to AudioManager.STREAM_RING,
        "notification" to AudioManager.STREAM_NOTIFICATION,
        "media" to AudioManager.STREAM_MUSIC,
        "alarm" to AudioManager.STREAM_ALARM,
        "call" to AudioManager.STREAM_VOICE_CALL,
    )

    // ---- find my phone ----

    fun ringCommand(context: Context, args: JSONObject): Commands.Result {
        if (args.optBoolean("stop")) { stopRing(context); return Commands.Result(true) }
        val seconds = args.optInt("seconds", 60).coerceIn(5, 300)
        return ring(context, seconds)
    }

    /**
     * Rings at full volume on the alarm stream, which plays on silent and through Do Not Disturb's
     * alarms-only setting. With Do Not Disturb access it also lifts total silence while it rings,
     * then puts everything back.
     */
    @Synchronized
    fun ring(context: Context, seconds: Int): Commands.Result {
        val app = context.applicationContext
        appContext = app
        main.removeCallbacks(stopper)
        if (player == null) {
            val am = app.getSystemService(AudioManager::class.java)
            val nm = app.getSystemService(NotificationManager::class.java)
            val saved = JSONObject().put("alarm", am.getStreamVolume(AudioManager.STREAM_ALARM))
            if (nm.isNotificationPolicyAccessGranted) {
                saved.put("filter", nm.currentInterruptionFilter)
                if (nm.currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_NONE) {
                    nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALARMS)
                }
            }
            ringSaved = saved
            am.setStreamVolume(AudioManager.STREAM_ALARM, am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)
            val uri = RingtoneManager.getActualDefaultRingtoneUri(app, RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                ?: Settings.System.DEFAULT_ALARM_ALERT_URI
            val mp = MediaPlayer()
            try {
                mp.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                mp.setDataSource(app, uri)
                mp.isLooping = true
                mp.prepare()
                mp.start()
            } catch (e: Exception) {
                mp.release()
                restore(app)
                return Commands.Result(false, "The phone wouldn't play its alarm sound: ${e.message ?: e.javaClass.simpleName}")
            }
            player = mp
            vibrator(app)?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 800, 400), 0))
            Notify.post(app, RING_ID, ringNotification(app))
            TetherService.refresh(app)
        }
        main.postDelayed(stopper, seconds * 1000L)
        return Commands.Result(true)
    }

    @Synchronized
    fun stopRing(context: Context) {
        val app = context.applicationContext
        main.removeCallbacks(stopper)
        player?.let { runCatching { it.stop() }; it.release() }
        player = null
        vibrator(app)?.cancel()
        restore(app)
        app.getSystemService(NotificationManager::class.java).cancel(RING_ID)
        TetherService.refresh(app)
    }

    private fun restore(app: Context) {
        val saved = ringSaved ?: return
        ringSaved = null
        val am = app.getSystemService(AudioManager::class.java)
        runCatching { am.setStreamVolume(AudioManager.STREAM_ALARM, saved.getInt("alarm"), 0) }
        if (saved.has("filter")) {
            val nm = app.getSystemService(NotificationManager::class.java)
            runCatching { if (nm.isNotificationPolicyAccessGranted) nm.setInterruptionFilter(saved.getInt("filter")) }
        }
    }

    private fun ringNotification(app: Context): Notification {
        val stop = PendingIntent.getBroadcast(
            app, RING_ID,
            Intent(app, ActionReceiver::class.java).setAction(ActionReceiver.STOP_RING),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(app, Notify.RINGING)
            .setSmallIcon(R.drawable.ic_stat_tether)
            .setContentTitle("Claude is ringing your phone")
            .setContentText("Tap to stop.")
            .setContentIntent(stop)
            .setDeleteIntent(stop)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .setCategory(Notification.CATEGORY_ALARM)
            .setOngoing(true)
            .build()
    }

    @Suppress("DEPRECATION")
    private fun vibrator(app: Context): Vibrator? = app.getSystemService(Vibrator::class.java)?.takeIf { it.hasVibrator() }

    // ---- ringer and volume ----

    fun ringerName(context: Context): String = when (context.getSystemService(AudioManager::class.java).ringerMode) {
        AudioManager.RINGER_MODE_SILENT -> "silent"
        AudioManager.RINGER_MODE_VIBRATE -> "vibrate"
        else -> "normal"
    }

    fun volumes(context: Context): JSONObject {
        val am = context.getSystemService(AudioManager::class.java)
        val o = JSONObject()
        for ((name, stream) in STREAMS) {
            val max = am.getStreamMaxVolume(stream)
            if (max > 0) o.put(name, Math.round(am.getStreamVolume(stream) * 100f / max))
        }
        return o
    }

    fun setRinger(context: Context, args: JSONObject): Commands.Result {
        val mode = when (args.optString("mode")) {
            "normal" -> AudioManager.RINGER_MODE_NORMAL
            "vibrate" -> AudioManager.RINGER_MODE_VIBRATE
            "silent" -> AudioManager.RINGER_MODE_SILENT
            else -> return Commands.Result(false, "Unknown ringer mode.")
        }
        return try {
            context.getSystemService(AudioManager::class.java).ringerMode = mode
            Commands.Result(true)
        } catch (e: SecurityException) {
            Commands.Result(false, "Android only lets Tether switch the ringer to or from silent with Do Not Disturb access on (Settings > Notifications > Do Not Disturb access).")
        }
    }

    fun setVolume(context: Context, args: JSONObject): Commands.Result {
        val am = context.getSystemService(AudioManager::class.java)
        val failed = mutableListOf<String>()
        for ((name, stream) in STREAMS) {
            if (!args.has(name)) continue
            val pct = args.optInt(name, -1).coerceIn(0, 100)
            val max = am.getStreamMaxVolume(stream)
            try {
                am.setStreamVolume(stream, Math.round(pct * max / 100f), 0)
            } catch (e: SecurityException) {
                failed += name
            }
        }
        return if (failed.isEmpty()) Commands.Result(true)
        else Commands.Result(false, "Android didn't let Tether change ${failed.joinToString(" and ")} (usually because Do Not Disturb is on and Tether has no Do Not Disturb access).")
    }

    // ---- stream mode ----

    fun streamCommand(context: Context, args: JSONObject): Commands.Result =
        if (args.optBoolean("on")) streamOn(context, args.optInt("minutes", 150).coerceIn(5, 720)) else { streamOff(context); Commands.Result(true) }

    /** Silences the phone for a stream (alarms still ring), and puts it back when the time is up. */
    fun streamOn(context: Context, minutes: Int): Commands.Result {
        val app = context.applicationContext
        val prefs = Prefs(app)
        val am = app.getSystemService(AudioManager::class.java)
        val nm = app.getSystemService(NotificationManager::class.java)
        if (prefs.streamUntil == 0L) {
            val saved = JSONObject().put("ringer", am.ringerMode)
            if (nm.isNotificationPolicyAccessGranted) saved.put("filter", nm.currentInterruptionFilter)
            prefs.streamSaved = saved.toString()
        }
        val until = System.currentTimeMillis() + minutes * 60_000L
        prefs.streamUntil = until
        if (nm.isNotificationPolicyAccessGranted) {
            nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALARMS)
        } else {
            runCatching { am.ringerMode = AudioManager.RINGER_MODE_VIBRATE }
        }
        at(app, until, ActionReceiver.STREAM_END)
        return Commands.Result(true)
    }

    fun streamOff(context: Context) {
        val app = context.applicationContext
        val prefs = Prefs(app)
        if (prefs.streamUntil == 0L) return
        val saved = runCatching { JSONObject(prefs.streamSaved) }.getOrNull()
        prefs.streamUntil = 0
        prefs.streamSaved = ""
        cancel(app, ActionReceiver.STREAM_END)
        if (saved != null) {
            val nm = app.getSystemService(NotificationManager::class.java)
            if (saved.has("filter") && nm.isNotificationPolicyAccessGranted) runCatching { nm.setInterruptionFilter(saved.getInt("filter")) }
            runCatching { app.getSystemService(AudioManager::class.java).ringerMode = saved.getInt("ringer") }
        }
    }

    /** Called after boot and whenever the schedule changes: stream mode by itself on the nights it's set for. */
    fun scheduleNightly(context: Context) {
        val app = context.applicationContext
        val prefs = Prefs(app)
        if (!prefs.streamScheduleOn) { cancel(app, ActionReceiver.STREAM_SCHEDULED_START); return }
        val c = Calendar.getInstance()
        c.set(Calendar.HOUR_OF_DAY, prefs.streamStartMin / 60)
        c.set(Calendar.MINUTE, prefs.streamStartMin % 60)
        c.set(Calendar.SECOND, 0)
        c.set(Calendar.MILLISECOND, 0)
        if (c.timeInMillis <= System.currentTimeMillis()) c.add(Calendar.DAY_OF_YEAR, 1)
        at(app, c.timeInMillis, ActionReceiver.STREAM_SCHEDULED_START)
        // If the phone restarted in the middle of a stream window, catch up.
        if (prefs.streamUntil in 1..System.currentTimeMillis()) streamOff(app)
        else if (prefs.streamUntil > 0) at(app, prefs.streamUntil, ActionReceiver.STREAM_END)
    }

    private fun pending(app: Context, action: String): PendingIntent = PendingIntent.getBroadcast(
        app, action.hashCode(),
        Intent(app, ActionReceiver::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun at(app: Context, time: Long, action: String) {
        val alarms = app.getSystemService(AlarmManager::class.java)
        val pi = pending(app, action)
        val exact = Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()
        if (exact) alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, time, pi)
        else alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, time, pi)
    }

    private fun cancel(app: Context, action: String) = app.getSystemService(AlarmManager::class.java).cancel(pending(app, action))
}
