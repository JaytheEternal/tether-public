package com.jaytheeternal.tether

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * One of Tether's own alarms. Repeating alarms have days (1 = Monday ... 7 = Sunday); one-time alarms have a
 * date. Both are wall-clock times, so they follow the phone's time zone. nextAt is the moment it is set for.
 */
data class OwnAlarm(
    val id: String,
    val label: String,
    val hour: Int,
    val minute: Int,
    val days: Set<Int> = emptySet(),
    val date: String = "",
    val on: Boolean = true,
    /** "hold": hold the button to stop. "sum": answer a sum to stop (a long hold still works). */
    val stop: String = HOLD,
    val flash: Boolean = true,
    val nextAt: Long = 0,
    /** Only for the app's test ring: an exact moment instead of a wall-clock time. */
    val at: Long = 0,
) {
    val repeats get() = days.isNotEmpty()

    fun json(): JSONObject = JSONObject()
        .put("id", id).put("label", label).put("hour", hour).put("minute", minute)
        .put("days", JSONArray(days.sorted())).put("date", date).put("on", on)
        .put("stop", stop).put("flash", flash).put("nextAt", nextAt).put("at", at)

    companion object {
        const val HOLD = "hold"
        const val SUM = "sum"
        private val ID = Regex("[A-Za-z0-9_-]{1,40}")

        /** Null when it isn't a usable alarm. */
        fun from(o: JSONObject): OwnAlarm? {
            val id = o.optString("id")
            val hour = o.optInt("hour", -1)
            val minute = o.optInt("minute", -1)
            if (!ID.matches(id) || hour !in 0..23 || minute !in 0..59) return null
            val d = o.optJSONArray("days") ?: JSONArray()
            val days = (0 until d.length()).map { d.optInt(it) }.filter { it in 1..7 }.toSet()
            val date = if (days.isEmpty()) o.optString("date") else ""
            val at = o.optLong("at")
            if (days.isEmpty() && at == 0L && runCatching { LocalDate.parse(date) }.isFailure) return null
            return OwnAlarm(
                id, o.optString("label").take(80), hour, minute, days, date, o.optBoolean("on", true),
                if (o.optString("stop") == SUM) SUM else HOLD, o.optBoolean("flash", true), o.optLong("nextAt"), at,
            )
        }
    }
}

/** An alarm that is ringing now. Kept on disk, so a killed app or a restarted phone picks it up again. */
data class Ringing(val ids: List<String>, val label: String, val stop: String, val flash: Boolean, val since: Long, val due: Long)

/**
 * Everything Tether knows about its own alarms, and the rules for them. Plain Kotlin with no Android in it,
 * so it can be tested on any computer. Alarms loads and saves it, and sets it with Android.
 */
class AlarmBook(
    val alarms: MutableList<OwnAlarm> = mutableListOf(),
    var ringing: Ringing? = null,
    /** Ids of the changes from the server already carried out, newest last. */
    val applied: MutableList<String> = mutableListOf(),
    /** What happened, newest last: rang, stopped, missed. */
    val events: MutableList<JSONObject> = mutableListOf(),
    /** Alarm volume and Do Not Disturb from before the ringing, to put back afterwards. -1 is nothing saved. */
    var oldVolume: Int = -1,
    var oldFilter: Int = -1,
) {
    fun json(): JSONObject = JSONObject()
        .put("alarms", JSONArray(alarms.map { it.json() }))
        .put("ringing", ringing?.let(::ringingJson) ?: JSONObject.NULL)
        .put("applied", JSONArray(applied)).put("events", JSONArray(events))
        .put("oldVolume", oldVolume).put("oldFilter", oldFilter)

    fun ringingJson(r: Ringing): JSONObject = JSONObject()
        .put("ids", JSONArray(r.ids)).put("label", r.label).put("stop", r.stop).put("flash", r.flash)
        .put("since", r.since).put("due", r.due)

    /** The moment this alarm should ring next: after `after` for a repeating one, its one moment otherwise. 0 when off. */
    fun next(a: OwnAlarm, after: Long, zone: ZoneId): Long {
        if (!a.on) return 0
        if (a.at > 0) return a.at
        val time = LocalTime.of(a.hour, a.minute)
        fun moment(d: LocalDate) = LocalDateTime.of(d, time).atZone(zone).toInstant().toEpochMilli()
        if (!a.repeats) return moment(LocalDate.parse(a.date))
        val today = Instant.ofEpochMilli(after).atZone(zone).toLocalDate()
        for (i in 0L..7L) {
            val d = today.plusDays(i)
            if (d.dayOfWeek.value in a.days) moment(d).let { if (it > after) return it }
        }
        return 0 // not reachable with at least one day
    }

    fun event(what: String, label: String, due: Long, at: Long, how: String? = null) {
        events.add(JSONObject().put("what", what).put("label", label).put("due", due).put("at", at).put("how", how ?: JSONObject.NULL))
        while (events.size > 30) events.removeAt(0)
    }

    /** Adds or replaces an alarm. */
    fun put(a: OwnAlarm, now: Long, zone: ZoneId): String? {
        val i = alarms.indexOfFirst { it.id == a.id }
        if (i < 0 && alarms.size >= MAX) return "There are already $MAX alarms."
        val set = a.copy(nextAt = next(a, now, zone))
        if (i < 0) alarms.add(set) else alarms[i] = set
        return null
    }

    fun delete(id: String): Boolean = alarms.removeAll { it.id == id }

    /**
     * Looks at the clock: moves alarms that are due into `ringing`, writes down those missed by more than
     * LATE (phone was off), and works out every next time again. Returns the alarms missed.
     * Safe to call at any time and any number of times; an alarm rings once.
     */
    fun check(now: Long, zone: ZoneId): List<OwnAlarm> {
        val missed = mutableListOf<OwnAlarm>()
        val due = mutableListOf<OwnAlarm>()
        val keep = mutableListOf<OwnAlarm>()
        for (a in alarms) {
            if (!a.on) { keep.add(a.copy(nextAt = 0)); continue }
            // A repeating alarm is due when the moment it was set for has come; a one-time alarm is
            // worked out again first, since its moment moves when the phone changes time zone.
            val t = if (a.repeats && a.nextAt > 0) a.nextAt else next(a, now, zone)
            if (t > now) { keep.add(a.copy(nextAt = next(a, now, zone))); continue }
            (if (now - t <= LATE) due else missed).add(a.copy(nextAt = t))
            if (a.repeats) keep.add(a.copy(nextAt = next(a, now, zone)))
        }
        alarms.clear()
        alarms.addAll(keep)
        for (a in missed) event("missed", a.label, a.nextAt, now)
        for (a in due.sortedBy { it.nextAt }) {
            event("rang", a.label, a.nextAt, now)
            val r = ringing
            ringing = Ringing(
                (r?.ids.orEmpty() + a.id).distinct(),
                a.label.ifBlank { r?.label.orEmpty() },
                if (a.stop == OwnAlarm.SUM || r?.stop == OwnAlarm.SUM) OwnAlarm.SUM else OwnAlarm.HOLD,
                a.flash || r?.flash == true,
                r?.since ?: now,
                r?.due ?: a.nextAt,
            )
        }
        return missed
    }

    /** Ends the ringing. False when nothing was. */
    fun stopRinging(now: Long, how: String): Boolean {
        val r = ringing ?: return false
        event("stopped", r.label, r.due, now, how)
        ringing = null
        return true
    }

    /** What carrying out the server's changes led to. */
    class Applied(var changed: Int = 0, var stop: Boolean = false)

    /** Carries out changes from the server, each once. */
    fun apply(changes: JSONArray, now: Long, zone: ZoneId): Applied {
        val out = Applied()
        for (i in 0 until changes.length()) {
            val c = changes.optJSONObject(i) ?: continue
            val id = c.optString("id")
            if (id.isBlank()) continue
            if (id !in applied) {
                when (c.optString("op")) {
                    "put" -> {
                        val a = c.optJSONObject("alarm")?.let { OwnAlarm.from(it) }?.copy(at = 0)
                        val problem = if (a == null) "The phone couldn't read this alarm." else put(a, now, zone)
                        if (problem != null) event("refused", c.optJSONObject("alarm")?.optString("label").orEmpty(), 0, now, problem)
                    }
                    "delete" -> delete(c.optString("alarmId"))
                    // Names the ringing it is meant for, so one that arrives late can't silence the next alarm.
                    "stop" -> if (ringing != null && c.optLong("since") == ringing?.since) out.stop = true
                    else -> event("refused", "", 0, now, "This Tether version doesn't know \"${c.optString("op")}\"; update the app.")
                }
                applied.add(id)
                while (applied.size > 200) applied.removeAt(0)
            }
            out.changed++ // counted again when it was already done, so the server hears about it again
        }
        return out
    }

    companion object {
        const val MAX = 50
        /** An alarm the phone was off for still rings when it comes back this soon; later it is only reported. */
        const val LATE = 30 * 60_000L

        /** The first day this time comes round again, for a one-time alarm. */
        fun nextDate(hour: Int, minute: Int, now: Long, zone: ZoneId): String {
            val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
            val later = LocalDateTime.of(today, LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli() > now
            return (if (later) today else today.plusDays(1)).toString()
        }

        fun from(text: String): AlarmBook {
            val o = runCatching { JSONObject(text) }.getOrDefault(JSONObject())
            fun <T> list(key: String, get: (JSONArray, Int) -> T?): MutableList<T> {
                val a = o.optJSONArray(key) ?: return mutableListOf()
                return (0 until a.length()).mapNotNull { get(a, it) }.toMutableList()
            }
            val r = o.optJSONObject("ringing")
            return AlarmBook(
                list("alarms") { a, i -> a.optJSONObject(i)?.let { OwnAlarm.from(it) } },
                r?.let {
                    val ids = it.optJSONArray("ids") ?: JSONArray()
                    Ringing((0 until ids.length()).map(ids::getString), it.optString("label"), it.optString("stop"), it.optBoolean("flash", true), it.optLong("since"), it.optLong("due"))
                },
                list("applied") { a, i -> a.optString(i) },
                list("events") { a, i -> a.optJSONObject(i) },
                o.optInt("oldVolume", -1), o.optInt("oldFilter", -1),
            )
        }
    }
}
