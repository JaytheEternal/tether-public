package com.jaytheeternal.tether

import android.app.Notification
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Android binds this service once the user grants Tether notification access. It sees every notification,
 * passes on only those from apps allowed in Tether (after hiding codes), and is how Tether clears
 * notifications and uses their Reply buttons.
 */
class TetherListener : NotificationListenerService() {
    /** Reply buttons of notifications that were passed on, by notification key. */
    val replyActions = ConcurrentHashMap<String, Notification.Action>()

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private val syncSoon = Runnable { SyncEngine.syncAsync(this) }
    private val poll = object : Runnable {
        override fun run() {
            // While the screen is on, or something is playing (so pause and skip land quickly with the phone in a
            // pocket), check in about once a minute. Otherwise the 15-minute background job covers it.
            if (getSystemService(PowerManager::class.java).isInteractive || Media.playing) SyncEngine.syncAsync(this@TetherListener)
            handler.postDelayed(this, prefs.pollSeconds * 1000L)
        }
    }
    private val screenOn = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = SyncEngine.syncAsync(context)
    }

    override fun onListenerConnected() {
        prefs = Prefs(this)
        SyncEngine.listener = this
        SyncEngine.requestFull()
        registerReceiver(screenOn, IntentFilter(Intent.ACTION_SCREEN_ON))
        handler.postDelayed(poll, 5_000)
        Workers.schedule(this)
        SyncEngine.syncAsync(this)
    }

    override fun onListenerDisconnected() {
        if (SyncEngine.listener === this) SyncEngine.listener = null
        handler.removeCallbacksAndMessages(null)
        runCatching { unregisterReceiver(screenOn) }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val note = toNote(sbn)
        if (note != null) SyncEngine.posted(note)
        // Never passed on themselves, but worth a check-in: Uber Driver going online (driving mode),
        // a player changing track (what's playing) and a missed call.
        if (note != null || watched(sbn)) debounce()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        replyActions.remove(sbn.key)
        if (SyncEngine.removed(sbn.key) || sbn.packageName in Driving.DRIVER_APPS) debounce()
    }

    private fun watched(sbn: StatusBarNotification): Boolean {
        val n = sbn.notification
        return sbn.packageName in Driving.DRIVER_APPS || n.category == "missed_call" ||
            (n.extras.containsKey(Notification.EXTRA_MEDIA_SESSION) && Prefs(this).shareMedia)
    }

    /** Batches bursts of notifications into one check-in. */
    private fun debounce() {
        handler.removeCallbacks(syncSoon)
        handler.postDelayed(syncSoon, 10_000)
    }

    /** Everything currently showing that may be passed on, for a full check-in. Returns their keys. */
    fun snapshot(): List<String> {
        val notes = activeNotifications.orEmpty().mapNotNull { toNote(it) }
        notes.forEach { SyncEngine.posted(it) }
        return notes.map { it.getString("key") }
    }

    private fun toNote(sbn: StatusBarNotification): JSONObject? {
        if (!::prefs.isInitialized) prefs = Prefs(this)
        if (prefs.paused) return null
        val n = sbn.notification
        val flags = n.flags
        if (sbn.isOngoing || flags and Notification.FLAG_GROUP_SUMMARY != 0 || flags and Notification.FLAG_FOREGROUND_SERVICE != 0) return null
        if (n.visibility == Notification.VISIBILITY_SECRET) return null
        if (n.category in SKIP_CATEGORIES) return null

        val pkg = sbn.packageName
        val label = Collectors.label(this, pkg)
        prefs.markSeen(pkg, label)
        if (!prefs.appAllowed(pkg, label)) return null

        val ex: Bundle = n.extras
        val title = (ex.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE) ?: ex.getCharSequence(Notification.EXTRA_TITLE))?.toString().orEmpty()
        val text = messages(ex)
            ?: ex.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.takeLast(5)?.joinToString(" / ")
            ?: (ex.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: ex.getCharSequence(Notification.EXTRA_TEXT))?.toString()
            ?: ""
        if (title.isBlank() && text.isBlank()) return null

        val reply = n.actions?.firstOrNull { a ->
            a.remoteInputs?.any { it.allowFreeFormInput } == true &&
                (Build.VERSION.SDK_INT < 28 || a.semanticAction == Notification.Action.SEMANTIC_ACTION_REPLY || a.semanticAction == Notification.Action.SEMANTIC_ACTION_NONE)
        }
        if (reply != null) replyActions[sbn.key] = reply else replyActions.remove(sbn.key)

        val conversation = n.category == Notification.CATEGORY_MESSAGE || ex.containsKey(Notification.EXTRA_MESSAGES)
        return JSONObject()
            .put("key", sbn.key)
            .put("pkg", pkg)
            .put("app", label)
            .put("title", Filters.redact(title).take(200))
            .put("text", Filters.redact(text).take(300))
            .put("postedAt", sbn.postTime)
            .put("conversation", conversation)
            .put("canReply", reply != null)
    }

    /** The last three messages of a chat-style notification, as "Sender: text". */
    @Suppress("DEPRECATION")
    private fun messages(ex: Bundle): String? {
        val arr = ex.getParcelableArray(Notification.EXTRA_MESSAGES) ?: return null
        val lines = arr.mapNotNull { it as? Bundle }.takeLast(3).mapNotNull { b ->
            val t = b.getCharSequence("text")?.toString() ?: return@mapNotNull null
            val sender = b.getCharSequence("sender")?.toString()
            if (sender.isNullOrBlank()) t else "$sender: $t"
        }
        return lines.joinToString(" / ").ifBlank { null }
    }

    companion object {
        private val SKIP_CATEGORIES = setOf(
            Notification.CATEGORY_TRANSPORT, Notification.CATEGORY_PROGRESS, Notification.CATEGORY_SERVICE,
            Notification.CATEGORY_SYSTEM, Notification.CATEGORY_CALL, Notification.CATEGORY_NAVIGATION,
        )
    }
}
