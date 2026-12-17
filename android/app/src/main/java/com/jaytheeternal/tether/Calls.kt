package com.jaytheeternal.tether

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CallLog
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject

/**
 * Missed calls from the phone's call log, read-only, last 48 hours, newest 30. The name is the one the
 * phone's dialer saved with the call (from contacts), so Tether needs no contacts permission.
 */
object Calls {
    fun granted(context: Context) =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED

    /** The list to report, or null when call log access is off or sharing calls is turned off. */
    fun missed(context: Context): JSONArray? {
        if (!Prefs(context).shareCalls || !granted(context)) return null
        val since = System.currentTimeMillis() - 48 * 3600_000L
        val out = JSONArray()
        val cols = arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.DATE, CallLog.Calls.NEW, CallLog.Calls.NUMBER_PRESENTATION)
        context.contentResolver.query(
            CallLog.Calls.CONTENT_URI, cols,
            "${CallLog.Calls.TYPE} = ? AND ${CallLog.Calls.DATE} >= ?",
            arrayOf(CallLog.Calls.MISSED_TYPE.toString(), since.toString()),
            "${CallLog.Calls.DATE} DESC",
        )?.use { c ->
            while (c.moveToNext() && out.length() < 30) {
                val presentation = c.getInt(4)
                val o = JSONObject().put("at", c.getLong(2)).put("isNew", c.getInt(3) == 1)
                if (presentation == CallLog.Calls.PRESENTATION_ALLOWED) {
                    c.getString(0)?.takeIf { it.isNotBlank() }?.let { o.put("number", it) }
                    c.getString(1)?.takeIf { it.isNotBlank() }?.let { o.put("name", it) }
                } else {
                    o.put("name", if (presentation == CallLog.Calls.PRESENTATION_RESTRICTED) "Private number" else "Unknown caller")
                }
                out.put(o)
            }
        }
        return out
    }
}
