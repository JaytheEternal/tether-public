package com.jaytheeternal.tether

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Settings backup: to a file the user picks, or to the Tether server (stored with this phone's data,
 * reached with the device token). Never includes the device token or anything secret.
 */
object Backup {
    fun toFile(context: Context, uri: Uri) {
        context.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(settings(context).toString(2).toByteArray()) }
    }

    /** Returns how many settings were restored. */
    fun fromFile(context: Context, uri: Uri): Int {
        val text = context.contentResolver.openInputStream(uri)!!.use { it.readBytes().decodeToString() }
        return apply(context, JSONObject(text))
    }

    /** Runs on a background thread. Returns when the server saved it. */
    fun toServer(context: Context): Long {
        val prefs = Prefs(context)
        val r = call(prefs, "POST", settings(context).toString())
        return r.optLong("savedAt")
    }

    /** Runs on a background thread. Returns how many settings were restored, or -1 when the server has none. */
    fun fromServer(context: Context): Int {
        val prefs = Prefs(context)
        val r = try { call(prefs, "GET", null) } catch (e: NoBackup) { return -1 }
        return apply(context, r.optJSONObject("settings") ?: r)
    }

    /** Settings and Tether's own alarms. */
    private fun settings(context: Context): JSONObject = Prefs(context).export().put("alarms", Alarms.export(context))

    private fun apply(context: Context, o: JSONObject): Int {
        val n = Prefs(context).import(o)
        o.optJSONArray("alarms")?.let { Alarms.import(context, it) }
        Motion.register(context)
        Sound.scheduleNightly(context)
        TetherService.refresh(context)
        return n
    }

    private class NoBackup : Exception()

    private fun call(prefs: Prefs, method: String, body: String?): JSONObject {
        if (prefs.token.length < 32) throw IllegalStateException("add the device token first")
        val conn = URL("${prefs.server}/device/settings").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 15_000
            conn.readTimeout = 20_000
            conn.setRequestProperty("Authorization", "Bearer ${prefs.token}")
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = conn.responseCode
            if (code == 404 && method == "GET") throw NoBackup()
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw IllegalStateException(if (code == 401) "the device token is wrong" else "HTTP $code")
            return JSONObject(text.ifBlank { "{}" })
        } finally {
            conn.disconnect()
        }
    }
}
