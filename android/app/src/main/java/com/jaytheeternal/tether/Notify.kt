package com.jaytheeternal.tether

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import org.json.JSONObject

/** Tether's own notification channels, and send_to_phone's notes from Claude. */
object Notify {
    const val TETHER = "tether"
    const val FROM_CLAUDE = "claude"
    const val RINGING = "ringing"
    const val SERVICE = "service"
    const val ALARMS = "alarms"

    fun channels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannels(
            listOf(
                NotificationChannel(TETHER, "Tether", NotificationManager.IMPORTANCE_HIGH),
                NotificationChannel(FROM_CLAUDE, "From Claude", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Links, notes and addresses Claude sends to your phone"
                },
                NotificationChannel(RINGING, "Find my phone", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Shown while your phone rings so you can stop it"
                    setSound(null, null)
                    setBypassDnd(true)
                },
                NotificationChannel(ALARMS, "Tether alarms", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Opens the alarm screen while an alarm rings. Turning this off can hide the Stop button."
                    setSound(null, null) // AlarmRinger makes the sound
                    enableVibration(false)
                    setBypassDnd(true)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                },
                NotificationChannel(SERVICE, "Live link and Hey Claude", NotificationManager.IMPORTANCE_MIN).apply {
                    description = "Android requires this while Tether keeps its live link open or listens for Hey Claude"
                    setShowBadge(false)
                },
            ),
        )
    }

    fun post(context: Context, id: Int, n: Notification) {
        channels(context)
        context.getSystemService(NotificationManager::class.java).notify(id, n)
    }

    /** send_to_phone: a note, link or address. Tapping opens the link or maps. */
    fun fromClaude(context: Context, args: JSONObject): Commands.Result {
        val title = args.optString("title").take(80).ifBlank { return Commands.Result(false, "No title.") }
        val text = args.optString("text").take(600)
        val url = args.optString("url")
        val address = args.optString("address").take(300)
        val open: Intent? = when {
            url.isNotBlank() -> {
                // Same check as the server: http(s) only, so nothing else can be opened from here.
                if (!Regex("^https?://\\S+$", RegexOption.IGNORE_CASE).matches(url)) return Commands.Result(false, "Only http(s) links can be sent.")
                Intent(Intent.ACTION_VIEW, Uri.parse(url))
            }
            address.isNotBlank() -> Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(address)))
            else -> null
        }
        val id = (System.currentTimeMillis() % Int.MAX_VALUE).toInt()
        val b = Notification.Builder(context, FROM_CLAUDE)
            .setSmallIcon(R.drawable.ic_stat_tether)
            .setContentTitle(title)
            .setContentText(text.ifBlank { url.ifBlank { address } })
            .setStyle(Notification.BigTextStyle().bigText(listOf(text, url, address).filter { it.isNotBlank() }.joinToString("\n")))
            .setAutoCancel(true)
        if (open != null) {
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            b.setContentIntent(PendingIntent.getActivity(context, id, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        }
        val copy = listOf(url, address, text).firstOrNull { it.isNotBlank() }
        if (copy != null) {
            val i = Intent(context, ActionReceiver::class.java).setAction(ActionReceiver.COPY).putExtra("text", copy).putExtra("id", id)
            b.addAction(Notification.Action.Builder(null, "Copy", PendingIntent.getBroadcast(context, id, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)).build())
        }
        post(context, id, b.build())
        return Commands.Result(true)
    }

    fun copy(context: Context, text: String) {
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("From Claude", text))
    }
}
