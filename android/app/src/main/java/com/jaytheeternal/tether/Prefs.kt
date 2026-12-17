package com.jaytheeternal.tether

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/**
 * Settings, kept in this app's private storage (other apps can't read it, and backups are off in
 * the manifest so the device token never lands in a cloud backup).
 */
class Prefs(context: Context) {
    private val p: SharedPreferences = context.applicationContext.getSharedPreferences("tether", Context.MODE_PRIVATE)

    var server: String
        get() = p.getString("server", BuildConfig.DEFAULT_SERVER)!!.trimEnd('/')
        set(v) = p.edit().putString("server", v.trim().trimEnd('/')).apply()

    var token: String
        get() = p.getString("token", "")!!
        set(v) = p.edit().putString("token", v.trim()).apply()

    /** Master switch: when paused, nothing is sent and no command runs. */
    var paused: Boolean
        get() = p.getBoolean("paused", false)
        set(v) = p.edit().putBoolean("paused", v).apply()

    var shareLocation: Boolean
        get() = p.getBoolean("shareLocation", true)
        set(v) = p.edit().putBoolean("shareLocation", v).apply()

    var shareUsage: Boolean
        get() = p.getBoolean("shareUsage", true)
        set(v) = p.edit().putBoolean("shareUsage", v).apply()

    var shareMedia: Boolean
        get() = p.getBoolean("shareMedia", true)
        set(v) = p.edit().putBoolean("shareMedia", v).apply()

    var shareCalls: Boolean
        get() = p.getBoolean("shareCalls", true)
        set(v) = p.edit().putBoolean("shareCalls", v).apply()

    /** auto (follows Uber Driver), on or off. */
    var drivingMode: String
        get() = p.getString("drivingMode", "auto")!!
        set(v) = p.edit().putString("drivingMode", if (v in setOf("auto", "on", "off")) v else "auto").apply()

    var drivingOn: Boolean
        get() = p.getBoolean("drivingOn", false)
        set(v) = p.edit().putBoolean("drivingOn", v).apply()

    var drivingSince: Long
        get() = p.getLong("drivingSince", 0)
        set(v) = p.edit().putLong("drivingSince", v).apply()

    var drivingEndedAt: Long
        get() = p.getLong("drivingEndedAt", 0)
        set(v) = p.edit().putLong("drivingEndedAt", v).apply()

    var drivingSource: String
        get() = p.getString("drivingSource", "uber")!!
        set(v) = p.edit().putString("drivingSource", v).apply()

    /** Last time Uber Driver was seen online or open. */
    var driverSeenAt: Long
        get() = p.getLong("driverSeenAt", 0)
        set(v) = p.edit().putLong("driverSeenAt", v).apply()

    var lastCallsSent: String
        get() = p.getString("lastCallsSent", "")!!
        set(v) = p.edit().putString("lastCallsSent", v).apply()

    var widgetTitle: String
        get() = p.getString("widgetTitle", "")!!
        set(v) = p.edit().putString("widgetTitle", v).apply()

    var widgetText: String
        get() = p.getString("widgetText", "")!!
        set(v) = p.edit().putString("widgetText", v).apply()

    var widgetAt: Long
        get() = p.getLong("widgetAt", 0)
        set(v) = p.edit().putLong("widgetAt", v).apply()

    /** Last check-in that reached the server, for the widget's status line. */
    var lastSyncOk: Long
        get() = p.getLong("lastSyncOk", 0)
        set(v) = p.edit().putLong("lastSyncOk", v).apply()

    var lastStatus: String
        get() = p.getString("lastStatus", "Not synced yet")!!
        set(v) = p.edit().putString("lastStatus", v).apply()

    var lastUsageSent: Long
        get() = p.getLong("lastUsageSent", 0)
        set(v) = p.edit().putLong("lastUsageSent", v).apply()

    var lastLocationSent: Long
        get() = p.getLong("lastLocationSent", 0)
        set(v) = p.edit().putLong("lastLocationSent", v).apply()

    var pollSeconds: Int
        get() = p.getInt("pollSeconds", 60)
        set(v) = p.edit().putInt("pollSeconds", v.coerceIn(15, 900)).apply()

    /** Whether an app's notifications are passed on. Never-apps are always false. */
    fun appAllowed(pkg: String, label: String): Boolean {
        if (Filters.isNever(pkg, label)) return false
        return p.getBoolean("app:$pkg", Filters.defaultOn(pkg, label))
    }

    /** True when the user turned this app off themselves in the list (used for what's playing). */
    fun appTurnedOff(pkg: String): Boolean = p.contains("app:$pkg") && !p.getBoolean("app:$pkg", true)

    fun setAppAllowed(pkg: String, allowed: Boolean) = p.edit().putBoolean("app:$pkg", allowed).apply()

    /** Apps seen posting notifications, for the list in the app: package -> label. */
    fun seenApps(): Map<String, String> {
        val o = JSONObject(p.getString("seen", "{}")!!)
        return o.keys().asSequence().associateWith { o.getString(it) }
    }

    fun markSeen(pkg: String, label: String) {
        val o = JSONObject(p.getString("seen", "{}")!!)
        if (o.optString(pkg) != label) p.edit().putString("seen", o.put(pkg, label).toString()).apply()
    }

    /**
     * Commands already carried out, with their results, so a command is never run twice (a reply
     * sent twice would be bad) even if the result didn't reach the server the first time.
     */
    fun doneCommands(): JSONObject = JSONObject(p.getString("done", "{}")!!)

    fun recordDone(id: Long, ok: Boolean, error: String?) {
        val o = doneCommands()
        o.put(id.toString(), JSONObject().put("ok", ok).put("error", error ?: JSONObject.NULL).put("reported", false))
        // Keep the newest 200.
        val keys = o.keys().asSequence().map { it.toLong() }.sorted().toList()
        keys.dropLast(200).forEach { o.remove(it.toString()) }
        p.edit().putString("done", o.toString()).apply()
    }

    fun unreportedResults(): JSONArray {
        val o = doneCommands()
        val out = JSONArray()
        for (k in o.keys()) {
            val r = o.getJSONObject(k)
            if (!r.getBoolean("reported")) out.put(JSONObject().put("id", k.toLong()).put("ok", r.getBoolean("ok")).put("error", r.opt("error")))
        }
        return out
    }

    fun markReported(ids: List<Long>) {
        if (ids.isEmpty()) return
        val o = doneCommands()
        ids.forEach { o.optJSONObject(it.toString())?.put("reported", true) }
        p.edit().putString("done", o.toString()).apply()
    }
}
