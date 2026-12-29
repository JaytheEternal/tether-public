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
    private val app = context.applicationContext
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

    /** auto (follows Uber Driver, motion and the car's Bluetooth), on or off. */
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

    // ---------- 1.0 ----------

    /** Instant commands: a foreground service keeps a WebSocket open so commands arrive in seconds. */
    var liveLink: Boolean
        get() = p.getBoolean("liveLink", true)
        set(v) = p.edit().putBoolean("liveLink", v).apply()

    /** Driving starts by itself when the phone senses it's in a moving vehicle (Activity Recognition). */
    var motionDriving: Boolean
        get() = p.getBoolean("motionDriving", true)
        set(v) = p.edit().putBoolean("motionDriving", v).apply()

    /** In a vehicle right now, by Activity Recognition, and when that last changed. */
    var inVehicle: Boolean
        get() = p.getBoolean("inVehicle", false)
        set(v) = p.edit().putBoolean("inVehicle", v).putLong("inVehicleAt", System.currentTimeMillis()).apply()
    val inVehicleAt: Long get() = p.getLong("inVehicleAt", 0)

    /** The car's Bluetooth device (address and name), picked in the app; empty for none. */
    var carAddress: String
        get() = p.getString("carAddress", "")!!
        set(v) = p.edit().putString("carAddress", v).apply()
    var carName: String
        get() = p.getString("carName", "")!!
        set(v) = p.edit().putString("carName", v).apply()
    var carConnected: Boolean
        get() = p.getBoolean("carConnected", false)
        set(v) = p.edit().putBoolean("carConnected", v).putLong("carConnectedAt", System.currentTimeMillis()).apply()
    val carConnectedAt: Long get() = p.getLong("carConnectedAt", 0)

    /** Save where the car is when a drive ends. */
    var rememberParking: Boolean
        get() = p.getBoolean("rememberParking", true)
        set(v) = p.edit().putBoolean("rememberParking", v).apply()

    /** A parking spot waiting to go out with the next check-in (JSON), or empty. */
    var pendingParked: String
        get() = p.getString("pendingParked", "")!!
        set(v) = p.edit().putString("pendingParked", v).apply()

    /** Pre-shift check: what it found the last time driving started (JSON), sent with the device report. */
    var preShift: String
        get() = p.getString("preShift", "")!!
        set(v) = p.edit().putString("preShift", v).apply()
    var preShiftCheck: Boolean
        get() = p.getBoolean("preShiftCheck", true)
        set(v) = p.edit().putBoolean("preShiftCheck", v).apply()

    /** "Hey Claude": off, always or charging. */
    var wakeMode: String
        get() = p.getString("wakeMode", "off")!!
        set(v) = p.edit().putString("wakeMode", if (v in setOf("off", "always", "charging")) v else "off").apply()
    /** What a wake opens: "voice" (Claude's voice mode, like holding the power button), "duet" or "none". */
    var wakeOpens: String
        get() = p.getString("wakeOpens", "voice")!!
        set(v) = p.edit().putString("wakeOpens", if (v in setOf("voice", "duet", "none")) v else "voice").apply()
    /** What the last wake did, for the phone report ("opened voice", or why it fell back). */
    var wakeResult: String
        get() = p.getString("wakeResult", "")!!
        set(v) = p.edit().putString("wakeResult", v).apply()
    /** "Learn my voice": use the personal check when one has been trained. */
    var voiceCheck: Boolean
        get() = p.getBoolean("voiceCheck", false)
        set(v) = p.edit().putBoolean("voiceCheck", v).apply()
    /** How many near misses (below the normal threshold) the personal check turned away as not the owner's voice. */
    var wakeBlocked: Int
        get() = p.getInt("wakeBlocked", 0)
        set(v) = p.edit().putInt("wakeBlocked", v).apply()
    var wakeHeardAt: Long
        get() = p.getLong("wakeHeardAt", 0)
        set(v) = p.edit().putLong("wakeHeardAt", v).apply()
    /** How sure the model must be, 0.3 (hears more, more false alarms) to 0.8. */
    var wakeThreshold: Float
        get() = p.getFloat("wakeThreshold", 0.5f)
        set(v) = p.edit().putFloat("wakeThreshold", v.coerceIn(0.3f, 0.8f)).apply()

    /** Lost mode, turned on by Claude: listen whatever the wake word setting, ring when heard. */
    var lostMode: Boolean
        get() = p.getBoolean("lostMode", false)
        set(v) = p.edit().putBoolean("lostMode", v).putLong("lostSince", if (v) System.currentTimeMillis() else 0).apply()
    val lostSince: Long get() = p.getLong("lostSince", 0)

    /** Stream mode: on until a time, with the sound settings to put back (JSON). */
    var streamUntil: Long
        get() = p.getLong("streamUntil", 0)
        set(v) = p.edit().putLong("streamUntil", v).apply()
    var streamSaved: String
        get() = p.getString("streamSaved", "")!!
        set(v) = p.edit().putString("streamSaved", v).apply()
    /** Nightly stream mode: minutes after midnight it starts and ends; on or off. */
    var streamScheduleOn: Boolean
        get() = p.getBoolean("streamScheduleOn", false)
        set(v) = p.edit().putBoolean("streamScheduleOn", v).apply()
    var streamStartMin: Int
        get() = p.getInt("streamStartMin", 60)
        set(v) = p.edit().putInt("streamStartMin", v.mod(1440)).apply()
    var streamEndMin: Int
        get() = p.getInt("streamEndMin", 180)
        set(v) = p.edit().putInt("streamEndMin", v.mod(1440)).apply()

    /** Bank and payment notifications: off unless turned on here, and then each app is still off until picked. */
    var bankAlerts: Boolean
        get() = p.getBoolean("bankAlerts", false)
        set(v) = p.edit().putBoolean("bankAlerts", v).apply()

    /**
     * The app that tapping the widget and Hey Claude open. Unset (or cleared in the app), it's Claude Duet
     * when that's installed, otherwise the Claude app.
     */
    var claudePackage: String
        get() = p.getString("claudePackage", null)?.takeIf { it.isNotBlank() } ?: defaultClaudePackage()
        set(v) = p.edit().apply { if (v.isBlank()) remove("claudePackage") else putString("claudePackage", v.trim()) }.apply()

    private fun defaultClaudePackage(): String =
        listOf("com.anthropic.aibo", "com.anthropic.claude").firstOrNull { app.packageManager.getLaunchIntentForPackage(it) != null }
            ?: "com.anthropic.claude"

    /** Whether an app's notifications are passed on. Password and authenticator apps are always false. */
    fun appAllowed(pkg: String, label: String): Boolean = when (Filters.tier(pkg, label)) {
        Filters.Tier.SECRET -> false
        Filters.Tier.BANK -> bankAlerts && p.getBoolean("app:$pkg", false)
        Filters.Tier.OFF -> p.getBoolean("app:$pkg", false)
        Filters.Tier.ON -> p.getBoolean("app:$pkg", true)
    }

    /** Per-app choices the user made: package -> on. For the settings backup. */
    fun appChoices(): Map<String, Boolean> =
        p.all.filterKeys { it.startsWith("app:") }.mapNotNull { (k, v) -> (v as? Boolean)?.let { k.removePrefix("app:") to it } }.toMap()

    /** Settings worth backing up, never the token or anything about the phone's own state. */
    fun export(): JSONObject {
        val o = JSONObject().put("version", 1)
        for (k in BACKUP_KEYS) p.all[k]?.let { o.put(k, it) }
        o.put("apps", JSONObject(appChoices() as Map<*, *>))
        o.put("seen", JSONObject(seenApps() as Map<*, *>))
        return o
    }

    /** Puts back what export() wrote. Returns how many app choices came back. */
    fun import(o: JSONObject): Int {
        val e = p.edit()
        for (k in BACKUP_KEYS) {
            if (!o.has(k)) continue
            when (val v = o.get(k)) {
                is Boolean -> e.putBoolean(k, v)
                is Int -> if (k == "wakeThreshold") e.putFloat(k, v.toFloat()) else e.putInt(k, v)
                is Double -> e.putFloat(k, v.toFloat())
                is String -> e.putString(k, v)
                is Long -> e.putInt(k, v.toInt())
            }
        }
        val apps = o.optJSONObject("apps") ?: JSONObject()
        for (pkg in apps.keys()) e.putBoolean("app:$pkg", apps.getBoolean(pkg))
        o.optJSONObject("seen")?.let { seen ->
            val mine = JSONObject(p.getString("seen", "{}")!!)
            for (pkg in seen.keys()) if (!mine.has(pkg)) mine.put(pkg, seen.getString(pkg))
            e.putString("seen", mine.toString())
        }
        e.apply()
        return apps.length()
    }

    private companion object {
        val BACKUP_KEYS = listOf(
            "server", "shareLocation", "shareUsage", "shareMedia", "shareCalls", "drivingMode", "liveLink", "motionDriving",
            "carAddress", "carName", "rememberParking", "preShiftCheck", "wakeMode", "wakeThreshold", "wakeOpens", "streamScheduleOn",
            "streamStartMin", "streamEndMin", "bankAlerts", "claudePackage",
        )
    }

    fun appChoice(pkg: String): Boolean? = if (p.contains("app:$pkg")) p.getBoolean("app:$pkg", false) else null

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
