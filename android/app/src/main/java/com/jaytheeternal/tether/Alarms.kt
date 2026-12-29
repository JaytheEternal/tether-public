package com.jaytheeternal.tether

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.UserManager
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.text.DateFormat
import java.time.LocalDate
import java.time.ZoneId
import java.util.Date
import java.util.UUID

/**
 * Tether's own alarms. The phone's copy is the one that rings: it is set with Android's alarm clock service,
 * needs no network and no server, and is kept in storage that can be read right after a restart, before the
 * phone is unlocked. Nothing in here may touch Prefs before the first unlock.
 */
object Alarms {
    private const val TAG = "TetherAlarms"
    private const val KEY = "book"
    private val lock = Any()

    /** Settings and receivers may hold any context; the alarm file is always in device-protected storage. */
    private fun file(context: Context) =
        (if (context.isDeviceProtectedStorage) context else context.createDeviceProtectedStorageContext())
            .getSharedPreferences("tether_alarms", Context.MODE_PRIVATE)

    fun read(context: Context): AlarmBook = synchronized(lock) { AlarmBook.from(file(context).getString(KEY, "") ?: "") }

    /** Reads, changes and saves in one step. Saved to disk before anything rings or is set. */
    fun <T> change(context: Context, block: (AlarmBook) -> T): T = synchronized(lock) {
        val book = AlarmBook.from(file(context).getString(KEY, "") ?: "")
        val r = block(book)
        file(context).edit().putString(KEY, book.json().toString()).commit()
        r
    }

    fun unlocked(context: Context): Boolean = context.getSystemService(UserManager::class.java).isUserUnlocked

    // ---------- setting them with Android ----------

    private fun intent(context: Context, id: String) = PendingIntent.getBroadcast(
        context, 0,
        Intent(context, AlarmReceiver::class.java).setAction(AlarmReceiver.DUE).setData(Uri.parse("tether-alarm://due/$id")).addFlags(Intent.FLAG_RECEIVER_FOREGROUND),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    fun canBeExact(context: Context): Boolean =
        Build.VERSION.SDK_INT < 31 || context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

    /**
     * The one entry point: rings what is due, reports what was missed, and sets every alarm with Android again.
     * Called when an alarm goes off, after a restart, an app update, a clock or time zone change, a change to
     * the list, and at every check-in, so a lost setting is put back within 15 minutes.
     */
    fun check(context: Context, restarted: Boolean = false) {
        val app = context.applicationContext ?: context
        val now = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        var missed: List<OwnAlarm> = emptyList()
        val before = mutableListOf<String>()
        var cutOff: Ringing? = null
        val book = change(app) { b ->
            before.addAll(b.alarms.map { it.id })
            // The phone went off while ringing. Soon after, it rings on; hours later it would only be a nuisance.
            b.ringing?.let { if (restarted && now - it.since > AlarmBook.LATE) { cutOff = it; b.stopRinging(now, "the phone was off") } }
            missed = b.check(now, zone)
            b
        }
        set(app, book, before)
        for (a in missed) missedNote(app, a.label, a.nextAt)
        cutOff?.let { missedNote(app, it.label, it.due) }
        if (book.ringing != null) {
            val fresh = !AlarmRinger.active
            AlarmRinger.start(app)
            // Tell the server, so Claude can see it ring and stop it if asked.
            if (fresh && unlocked(app)) SyncEngine.syncAsync(app)
        }
        else if (cutOff != null) AlarmRinger.putBack(app)
    }

    private fun set(context: Context, book: AlarmBook, before: List<String>) {
        val am = context.getSystemService(AlarmManager::class.java)
        val show = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val on = book.alarms.filter { it.on && it.nextAt > 0 }
        for (id in before - on.map { it.id }.toSet()) runCatching { am.cancel(intent(context, id)) }
        for (a in on) {
            try {
                // Android's alarm clock service: exact, wakes a sleeping phone, and shows the clock icon.
                am.setAlarmClock(AlarmManager.AlarmClockInfo(a.nextAt, show), intent(context, a.id))
            } catch (e: SecurityException) {
                // Android 12 with "Alarms & reminders" turned off. Close to on time is better than nothing.
                Log.w(TAG, "exact alarms are off", e)
                runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, a.nextAt, intent(context, a.id)) }
            }
        }
    }

    /** While ringing: comes back in a minute if Android ends the app, and rings on. Each look moves it along. */
    fun guard(context: Context, on: Boolean) {
        val am = context.getSystemService(AlarmManager::class.java)
        val pi = intent(context, "guard")
        runCatching {
            if (on && canBeExact(context)) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + 60_000, pi)
            else if (on) am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + 60_000, pi)
            else am.cancel(pi)
        }
    }

    // ---------- changes ----------

    /** From the app's own screen. Returns what's wrong, or null. */
    fun put(context: Context, a: OwnAlarm): String? {
        val problem = change(context) { it.put(a, System.currentTimeMillis(), ZoneId.systemDefault()) }
        check(context)
        return problem
    }

    fun delete(context: Context, id: String) {
        change(context) { it.delete(id) }
        runCatching { context.getSystemService(AlarmManager::class.java).cancel(intent(context, id)) }
        check(context)
    }

    /** A real ring, about 10 seconds from now, so the screen can be locked first. */
    fun test(context: Context) {
        put(context, OwnAlarm("test", "Test alarm", 0, 0, date = LocalDate.now().toString(), at = System.currentTimeMillis() + 10_000))
    }

    /** Changes waiting on the server. Returns how many there were. */
    fun apply(context: Context, changes: JSONArray): Int {
        if (changes.length() == 0) return 0
        val before = read(context).alarms.map { it.id }
        val r = change(context) { it.apply(changes, System.currentTimeMillis(), ZoneId.systemDefault()) }
        val left = read(context).alarms.map { it.id }.toSet()
        val am = context.getSystemService(AlarmManager::class.java)
        for (id in before) if (id !in left) runCatching { am.cancel(intent(context, id)) }
        if (r.stop) AlarmRinger.stop(context, "Claude")
        check(context)
        return r.changed
    }

    // ---------- what the server and the backup get ----------

    fun report(context: Context): JSONObject {
        val b = read(context)
        val nm = context.getSystemService(NotificationManager::class.java)
        return JSONObject()
            .put("list", JSONArray(b.alarms.map { it.json() }))
            .put("applied", JSONArray(b.applied.takeLast(100)))
            .put("events", JSONArray(b.events))
            .put("ringing", b.ringing?.let(b::ringingJson) ?: JSONObject.NULL)
            .put("zone", ZoneId.systemDefault().id)
            .put("exact", canBeExact(context))
            .put("fullScreen", fullScreen(context))
            .put("notifications", nm.areNotificationsEnabled())
            // Total silence mutes alarms too, and from Android 15 an app can't lift it.
            .put("silenced", nm.currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_NONE)
    }

    fun fullScreen(context: Context): Boolean =
        Build.VERSION.SDK_INT < 34 || context.getSystemService(NotificationManager::class.java).canUseFullScreenIntent()

    fun export(context: Context): JSONArray = JSONArray(read(context).alarms.filter { it.at == 0L }.map { it.json() })

    /** Adds alarms from a backup that aren't on the phone. One-time alarms whose day has gone are left out. */
    fun import(context: Context, list: JSONArray) {
        val now = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        change(context) { b ->
            for (i in 0 until list.length()) {
                val a = list.optJSONObject(i)?.let { OwnAlarm.from(it) }?.copy(at = 0) ?: continue
                if (b.alarms.any { it.id == a.id }) continue
                if (a.on && b.next(a, now, zone) <= now) continue
                b.put(a, now, zone)
            }
        }
        check(context)
    }

    // ---------- words ----------

    fun time(at: Long): String = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(at))

    private fun missedNote(context: Context, label: String, due: Long) = runCatching {
        Notify.post(
            context, MISSED_ID,
            Notification.Builder(context, Notify.TETHER).setSmallIcon(R.drawable.ic_stat_tether)
                .setContentTitle("Missed alarm: ${time(due)}")
                .setContentText(listOf(label, "The phone was off or its clock changed.").filter { it.isNotBlank() }.joinToString(". "))
                .setAutoCancel(true).build(),
        )
    }

    fun newId(): String = UUID.randomUUID().toString().take(8)

    fun canNotify(context: Context): Boolean = Build.VERSION.SDK_INT < 33 ||
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private const val MISSED_ID = 4106
}

/** Alarms going off, the notification's Stop button, and everything that makes Android forget or move alarms. */
class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            STOP -> AlarmRinger.stop(context, "the notification")
            Intent.ACTION_LOCKED_BOOT_COMPLETED, Intent.ACTION_BOOT_COMPLETED -> Alarms.check(context, restarted = true)
            // DUE, and the clock, time zone, app update and exact-alarm permission broadcasts.
            else -> Alarms.check(context)
        }
    }

    companion object {
        const val DUE = "com.jaytheeternal.tether.ALARM_DUE"
        const val STOP = "com.jaytheeternal.tether.ALARM_STOP"
    }
}
