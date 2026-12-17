package com.jaytheeternal.tether

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.AlarmClock
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import org.json.JSONObject
import java.util.Calendar
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Carries out what Claude queued: clear, reply, Do Not Disturb, alarm, timer, media buttons, driving mode. */
object Commands {
    data class Result(val ok: Boolean, val error: String? = null)

    /** Clearing and replying go through the notification listener, so they wait until it's connected. */
    fun needsListener(kind: String) = kind == "dismiss" || kind == "reply" || kind == "media"

    fun run(context: Context, listener: TetherListener?, kind: String, args: JSONObject): Result = try {
        when (kind) {
            "dismiss" -> dismiss(listener!!, args)
            "reply" -> reply(context, listener!!, args)
            "dnd" -> dnd(context, listener, args)
            "alarm" -> alarm(context, args)
            "timer" -> timer(context, args)
            "media" -> Media.control(context, args)
            "driving" -> Driving.setMode(context, args.optString("mode"))
            else -> Result(false, "This Tether app version doesn't know \"$kind\"; update the app.")
        }
    } catch (e: Exception) {
        Result(false, e.message ?: e.javaClass.simpleName)
    }

    private fun dismiss(listener: TetherListener, args: JSONObject): Result {
        val keys = args.optJSONArray("keys") ?: return Result(false, "No notifications named.")
        for (i in 0 until keys.length()) listener.cancelNotification(keys.getString(i))
        return Result(true)
    }

    private fun reply(context: Context, listener: TetherListener, args: JSONObject): Result {
        val key = args.getString("key")
        val text = args.getString("text")
        val action: Notification.Action = listener.replyActions[key]
            ?: return Result(false, "That notification is gone or has no Reply button any more, so nothing was sent.")
        val inputs = action.remoteInputs ?: return Result(false, "No reply box on that notification, so nothing was sent.")
        val results = Bundle()
        inputs.filter { it.allowFreeFormInput }.forEach { results.putCharSequence(it.resultKey, text) }
        if (results.isEmpty) return Result(false, "That notification takes no typed reply, so nothing was sent.")
        val fill = Intent().addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        RemoteInput.addResultsToIntent(inputs, fill, results)
        action.actionIntent.send(context, 0, fill)
        return Result(true)
    }

    private fun dnd(context: Context, listener: TetherListener?, args: JSONObject): Result {
        val filter = when (args.getString("mode")) {
            "off" -> NotificationManager.INTERRUPTION_FILTER_ALL
            "priority" -> NotificationManager.INTERRUPTION_FILTER_PRIORITY
            "alarms" -> NotificationManager.INTERRUPTION_FILTER_ALARMS
            "silent" -> NotificationManager.INTERRUPTION_FILTER_NONE
            else -> return Result(false, "Unknown Do Not Disturb mode.")
        }
        setFilter(context, listener, filter)?.let { return Result(false, it) }
        val wm = WorkManager.getInstance(context)
        val minutes = args.optInt("minutes", 0)
        if (filter == NotificationManager.INTERRUPTION_FILTER_ALL) {
            wm.cancelUniqueWork(DndOffWorker.NAME)
        } else if (minutes > 0) {
            wm.enqueueUniqueWork(
                DndOffWorker.NAME, ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<DndOffWorker>().setInitialDelay(minutes.toLong(), TimeUnit.MINUTES).build(),
            )
        }
        return Result(true)
    }

    /** Returns an error message, or null when it worked. */
    fun setFilter(context: Context, listener: TetherListener?, filter: Int): String? {
        val nm = context.getSystemService(NotificationManager::class.java)
        return when {
            nm.isNotificationPolicyAccessGranted -> { nm.setInterruptionFilter(filter); null }
            listener != null -> { listener.requestInterruptionFilter(filter); null }
            else -> "Do Not Disturb access is off for Tether (Settings > Notifications > Do Not Disturb access)."
        }
    }

    private val DAY = mapOf(
        "sun" to Calendar.SUNDAY, "mon" to Calendar.MONDAY, "tue" to Calendar.TUESDAY, "wed" to Calendar.WEDNESDAY,
        "thu" to Calendar.THURSDAY, "fri" to Calendar.FRIDAY, "sat" to Calendar.SATURDAY,
    )

    private fun alarm(context: Context, args: JSONObject): Result {
        val hour = args.getInt("hour")
        val minute = args.optInt("minute", 0)
        val intent = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, minute)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        args.optString("label").takeIf { it.isNotBlank() }?.let { intent.putExtra(AlarmClock.EXTRA_MESSAGE, it) }
        args.optJSONArray("days")?.let { arr ->
            val days = ArrayList<Int>((0 until arr.length()).mapNotNull { DAY[arr.getString(it)] })
            if (days.isNotEmpty()) intent.putExtra(AlarmClock.EXTRA_DAYS, days)
        }
        return openClock(context, intent, "Set alarm %d:%02d".format(hour, minute))
    }

    private fun timer(context: Context, args: JSONObject): Result {
        val seconds = args.getInt("seconds")
        val intent = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        args.optString("label").takeIf { it.isNotBlank() }?.let { intent.putExtra(AlarmClock.EXTRA_MESSAGE, it) }
        return openClock(context, intent, "Start a ${seconds / 60} min timer")
    }

    /**
     * Android stops apps from opening other apps from the background. With "Display over other apps"
     * granted, Tether shows a 1-pixel see-through window for a moment, which Android 15 requires for
     * that exception, and hands the alarm to the clock app. Without it, Tether leaves a notification
     * that sets the alarm with one tap, and reports that back to Claude.
     */
    private fun openClock(context: Context, intent: Intent, what: String): Result {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (intent.resolveActivity(context.packageManager) == null) return Result(false, "No clock app on the phone takes alarms or timers.")
        if (Settings.canDrawOverlays(context)) {
            // Called on a background thread (check-ins never run on the main one), so waiting here is safe.
            val error = AtomicReference<String?>("the phone didn't open the clock app in time")
            val done = CountDownLatch(1)
            val main = Handler(Looper.getMainLooper())
            main.post {
                val wm = context.getSystemService(WindowManager::class.java)
                val view = View(context)
                try {
                    wm.addView(
                        view,
                        WindowManager.LayoutParams(
                            1, 1, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                            PixelFormat.TRANSLUCENT,
                        ),
                    )
                } catch (e: Exception) {
                    error.set(e.message ?: "couldn't show the overlay")
                    done.countDown()
                    return@post
                }
                // Android 15 only counts the overlay once it is actually on screen: give it a frame or two.
                main.postDelayed({
                    try {
                        context.startActivity(intent)
                        error.set(null)
                    } catch (e: Exception) {
                        error.set(e.message ?: "couldn't open the clock app")
                    } finally {
                        main.postDelayed({ runCatching { wm.removeView(view) } }, 1500)
                        done.countDown()
                    }
                }, 150)
            }
            // A timeout leaves the "didn't open" error in place, so it falls through to the tap-to-set notification.
            done.await(5, TimeUnit.SECONDS)
            if (error.get() == null) return Result(true)
        }
        tapToSet(context, intent, what)
        return Result(false, "The phone wouldn't let Tether open the clock app in the background, so it left a notification: \"$what\". Tap it to finish. Turning on \"Display over other apps\" for Tether fixes this.")
    }

    private fun tapToSet(context: Context, intent: Intent, what: String) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("tether", "Tether", NotificationManager.IMPORTANCE_HIGH))
        val pi = PendingIntent.getActivity(context, what.hashCode(), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        nm.notify(
            what.hashCode(),
            Notification.Builder(context, "tether")
                .setSmallIcon(R.drawable.ic_stat_tether)
                .setContentTitle(what)
                .setContentText("From Claude. Tap to set it in your clock app.")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build(),
        )
    }
}
