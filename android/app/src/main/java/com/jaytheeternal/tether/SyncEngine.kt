package com.jaytheeternal.tether

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors

/**
 * One check-in with the Worker: sends what changed (notifications, removals, battery and friends,
 * rough location, screen time, results of earlier commands) and runs the commands that come back.
 * Check-ins run one at a time on a single background thread.
 */
object SyncEngine {
    @Volatile var listener: TetherListener? = null

    private val exec = Executors.newSingleThreadExecutor()
    private val lock = Any()
    private val pendingPosted = LinkedHashMap<String, JSONObject>()
    private val pendingRemoved = LinkedHashSet<String>()
    /** Keys of notifications passed on, so removals of anything never sent stay on the phone. */
    private val sentKeys = HashSet<String>()
    @Volatile private var fullDue = true

    fun posted(note: JSONObject) = synchronized(lock) {
        val key = note.getString("key")
        pendingRemoved.remove(key)
        pendingPosted[key] = note
        sentKeys.add(key)
    }

    /** Returns true when the key had been passed on, so the removal is worth sending. */
    fun removed(key: String): Boolean = synchronized(lock) {
        pendingPosted.remove(key)
        if (!sentKeys.remove(key)) return false
        pendingRemoved.add(key)
        true
    }

    fun requestFull() { fullDue = true }

    fun syncAsync(context: Context, then: (() -> Unit)? = null) {
        val app = context.applicationContext
        exec.execute {
            try { runCatching { syncNow(app) } } finally { then?.invoke() }
        }
    }

    /** Runs a check-in on the calling thread. Returns a one-line status for the app's screen. */
    @Synchronized
    fun syncNow(context: Context): String {
        // First, and also when paused: a lost alarm setting is put back within one check-in.
        runCatching { Alarms.check(context) }
        val prefs = Prefs(context)
        if (prefs.paused) { runCatching { TetherWidget.update(context) }; return status(prefs, "Paused") }
        if (!prefs.server.startsWith("https://") && !prefs.server.startsWith("http://")) return status(prefs, "Add the server address first")
        if (prefs.token.length < 32) return status(prefs, "Add the device token first")

        val l = listener
        val now = System.currentTimeMillis()
        val device = Collectors.device(context, l != null).put("driving", Driving.evaluate(context, l))
        addOneOh(context, prefs, device)
        val body = JSONObject().put("device", device)
        runCatching { body.put("alarms", Alarms.report(context)) }
        val parked = prefs.pendingParked
        if (parked.isNotBlank()) runCatching { body.put("parked", JSONObject(parked)) }
        if (l != null) runCatching { Media.report(context) }.getOrNull()?.let { body.put("media", it) }
        // Missed calls go when the list changed, and with every full check-in.
        val calls = runCatching { Calls.missed(context) }.getOrNull()
        val callsText = calls?.toString()
        if (calls != null && (fullDue || callsText != prefs.lastCallsSent)) body.put("calls", calls)

        var activeKeys: List<String>? = null
        if (fullDue && l != null) {
            synchronized(lock) { sentKeys.clear() }
            activeKeys = runCatching { l.snapshot() }.getOrNull()
            activeKeys?.let { body.put("activeKeys", JSONArray(it)) }
        }
        val posted: List<JSONObject>
        val removed: List<String>
        synchronized(lock) {
            posted = pendingPosted.values.toList(); pendingPosted.clear()
            removed = pendingRemoved.toList(); pendingRemoved.clear()
        }
        if (posted.isNotEmpty()) body.put("posted", JSONArray(posted))
        if (removed.isNotEmpty()) body.put("removed", JSONArray(removed))

        val results = prefs.unreportedResults()
        if (results.length() > 0) body.put("results", results)

        var sentLocation = false
        if (prefs.shareLocation && now - prefs.lastLocationSent > 10 * 60_000) {
            Collectors.location(context)?.let { body.put("location", it); sentLocation = true }
        }
        var sentUsage = false
        if (prefs.shareUsage && now - prefs.lastUsageSent > 15 * 60_000) {
            Collectors.usage(context)?.let { body.put("usage", it); sentUsage = true }
        }

        val answer = try {
            post(prefs, body)
        } catch (e: Exception) {
            // Put back what didn't go, so the next check-in carries it.
            synchronized(lock) {
                posted.forEach { pendingPosted.putIfAbsent(it.getString("key"), it) }
                pendingRemoved.addAll(removed.filter { it !in pendingPosted })
            }
            return status(prefs, "Couldn't reach the server: ${e.message}")
        }

        if (activeKeys != null) fullDue = false
        if (parked.isNotBlank() && prefs.pendingParked == parked) prefs.pendingParked = ""
        if (body.has("calls")) prefs.lastCallsSent = callsText.orEmpty()
        prefs.lastSyncOk = now
        answer.optJSONObject("widget")?.let { w ->
            val at = w.optLong("at")
            if (at != prefs.widgetAt) {
                prefs.widgetTitle = w.optString("title")
                prefs.widgetText = w.optString("text")
                prefs.widgetAt = at
            }
        }
        prefs.markReported((0 until results.length()).map { results.getJSONObject(it).getLong("id") })
        if (sentLocation) prefs.lastLocationSent = now
        if (sentUsage) prefs.lastUsageSent = now
        prefs.pollSeconds = answer.optInt("pollSeconds", 60)

        val ran = runCommands(context, prefs, answer.optJSONArray("commands") ?: JSONArray()) +
            runCatching { Alarms.apply(context, answer.optJSONArray("alarmChanges") ?: JSONArray()) }.getOrDefault(0)
        runCatching { TetherWidget.update(context) }
        // Report results straight away rather than at the next check-in.
        if (ran > 0) exec.execute { runCatching { syncNow(context) } }
        return status(prefs, "Synced${if (ran > 0) ", ran $ran command${if (ran > 1) "s" else ""}" else ""}")
    }

    /** The 1.0 parts of the device report: live link, wake word, lost and stream mode, sound, pre-shift check. */
    private fun addOneOh(context: Context, prefs: Prefs, device: JSONObject) {
        device.put("live", prefs.liveLink)
        device.put(
            "wake",
            JSONObject()
                .put("mode", prefs.wakeMode)
                .put("listening", WakeWord.listening)
                .put("silenced", WakeWord.listening && WakeWord.silenced)
                .put("frames", WakeWord.frames)
                .put("peak", if (WakeWord.peakAt > 0) JSONObject().put("score", WakeWord.peak.toDouble()).put("at", WakeWord.peakAt) else JSONObject.NULL)
                .put("micHeld", TetherService.micHeld)
                .put("error", prefs.lastStatus.takeIf { it.startsWith("Hey Claude") } ?: JSONObject.NULL)
                .put("ready", WakeWord.modelsPresent(context))
                .put("heardAt", if (prefs.wakeHeardAt > 0) prefs.wakeHeardAt else JSONObject.NULL)
                .put("result", prefs.wakeResult.ifBlank { JSONObject.NULL })
                .put("target", runCatching { WakeTarget.describe(context) }.getOrDefault(JSONObject.NULL))
                .put(
                    "voiceCheck",
                    JSONObject()
                        .put("trained", Voice.hasCheck(context))
                        .put("on", prefs.voiceCheck && Voice.hasCheck(context))
                        .put("trainedAt", if (Voice.hasCheck(context)) Voice.checkTrainedAt(context) else JSONObject.NULL)
                        .put("clips", Voice.clipsDone(context))
                        .put("turnedAway", prefs.wakeBlocked),
                ),
        )
        device.put("lost", JSONObject().put("on", prefs.lostMode).put("since", if (prefs.lostMode) prefs.lostSince else JSONObject.NULL))
        val until = prefs.streamUntil
        device.put("stream", JSONObject().put("on", until > System.currentTimeMillis()).put("until", if (until > 0) until else JSONObject.NULL))
        runCatching { device.put("ringer", Sound.ringerName(context)) }
        runCatching { device.put("volumes", Sound.volumes(context)) }
        val pre = prefs.preShift
        device.put("preShift", if (pre.isBlank()) JSONObject.NULL else runCatching { JSONObject(pre) }.getOrDefault(JSONObject.NULL))
    }

    private fun runCommands(context: Context, prefs: Prefs, commands: JSONArray): Int {
        val done = prefs.doneCommands()
        var ran = 0
        for (i in 0 until commands.length()) {
            val c = commands.getJSONObject(i)
            val id = c.getLong("id")
            val kind = c.getString("kind")
            if (done.has(id.toString())) {
                // Already carried out; its result goes out again in case the server missed it.
                done.getJSONObject(id.toString()).put("reported", false)
                prefs.recordDone(id, done.getJSONObject(id.toString()).getBoolean("ok"), done.getJSONObject(id.toString()).optString("error").ifBlank { null })
                ran++
                continue
            }
            val l = listener
            if (Commands.needsListener(kind) && l == null) continue // waits until notification access is connected
            val r = Commands.run(context, l, kind, c.optJSONObject("args") ?: JSONObject())
            prefs.recordDone(id, r.ok, r.error)
            ran++
        }
        return ran
    }

    private fun post(prefs: Prefs, body: JSONObject): JSONObject {
        val conn = URL("${prefs.server}/device/sync").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15_000
            conn.readTimeout = 20_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Authorization", "Bearer ${prefs.token}")
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val msg = runCatching { JSONObject(text).optString("error") }.getOrNull().orEmpty()
                throw IllegalStateException(if (code == 401) "the device token is wrong" else "HTTP $code $msg".trim())
            }
            return JSONObject(text.ifBlank { "{}" })
        } finally {
            conn.disconnect()
        }
    }

    private fun status(prefs: Prefs, what: String): String {
        val s = "$what (${DateFormat.getTimeInstance(DateFormat.SHORT).format(Date())})"
        prefs.lastStatus = s
        return s
    }
}
