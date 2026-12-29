package com.jaytheeternal.tether

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject

/**
 * What's playing, in any app with media controls, and the play/pause/skip buttons. Android hands
 * these to apps with notification access, which Tether already has. Players from never-shared apps,
 * and from apps the user turned off in Tether's list, are left out.
 */
object Media {
    /** Something was playing at the last look; the listener then checks in every minute even with the screen off. */
    @Volatile var playing = false

    private fun sessions(context: Context): List<MediaController> = try {
        context.getSystemService(MediaSessionManager::class.java)
            .getActiveSessions(ComponentName(context, TetherListener::class.java))
    } catch (_: SecurityException) {
        emptyList() // notification access is off
    }

    private fun allowed(context: Context, prefs: Prefs, c: MediaController): Boolean {
        val label = Collectors.label(context, c.packageName)
        return !Filters.isSecret(c.packageName, label) && !(Filters.isBank(c.packageName, label) && !prefs.appAllowed(c.packageName, label)) && !prefs.appTurnedOff(c.packageName)
    }

    private fun stateName(s: Int?) = when (s) {
        PlaybackState.STATE_PLAYING -> "playing"
        PlaybackState.STATE_PAUSED -> "paused"
        PlaybackState.STATE_STOPPED, PlaybackState.STATE_NONE -> "stopped"
        PlaybackState.STATE_BUFFERING, PlaybackState.STATE_CONNECTING -> "buffering"
        else -> "other"
    }

    /** The players to report, playing ones first, at most 3. Empty when sharing is off. */
    fun report(context: Context): JSONArray {
        val prefs = Prefs(context)
        val out = JSONArray()
        if (!prefs.shareMedia) { playing = false; return out }
        val list = sessions(context).filter { allowed(context, prefs, it) }
            .sortedByDescending { it.playbackState?.state == PlaybackState.STATE_PLAYING }
        playing = list.any { it.playbackState?.state == PlaybackState.STATE_PLAYING }
        for (c in list.take(3)) {
            val md = c.metadata
            val st = c.playbackState
            val o = JSONObject()
                .put("app", Collectors.label(context, c.packageName))
                .put("pkg", c.packageName)
                .put("state", stateName(st?.state))
            md?.getString(MediaMetadata.METADATA_KEY_TITLE)?.let { o.put("title", Filters.redact(it).take(200)) }
            (md?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: md?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST))
                ?.let { o.put("artist", Filters.redact(it).take(200)) }
            md?.getString(MediaMetadata.METADATA_KEY_ALBUM)?.let { o.put("album", Filters.redact(it).take(200)) }
            md?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.takeIf { it > 0 }?.let { o.put("durationMs", it) }
            if (st != null && st.position >= 0) {
                // The position is as of the player's last update; move it on by the time since, if playing.
                val moved = if (st.state == PlaybackState.STATE_PLAYING && st.lastPositionUpdateTime > 0)
                    ((SystemClock.elapsedRealtime() - st.lastPositionUpdateTime) * st.playbackSpeed).toLong() else 0L
                o.put("positionMs", st.position + moved)
            }
            out.put(o)
        }
        return out
    }

    fun control(context: Context, args: JSONObject): Commands.Result {
        val prefs = Prefs(context)
        val action = args.optString("action")
        val app = args.optString("app").trim().lowercase()
        val list = sessions(context).filter { allowed(context, prefs, it) }
        if (list.isEmpty()) return Commands.Result(false, "No app on the phone has a player open right now.")
        val c = if (app.isNotEmpty()) {
            list.firstOrNull { Collectors.label(context, it.packageName).lowercase().contains(app) || it.packageName.lowercase().contains(app) }
                ?: return Commands.Result(false, "No player open in \"$app\". Open: ${list.joinToString { Collectors.label(context, it.packageName) }}.")
        } else {
            list.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: list.first()
        }
        val t = c.transportControls
        when (action) {
            "play" -> t.play()
            "pause" -> t.pause()
            "toggle" -> if (c.playbackState?.state == PlaybackState.STATE_PLAYING) t.pause() else t.play()
            "next" -> t.skipToNext()
            "previous" -> t.skipToPrevious()
            "stop" -> t.stop()
            else -> return Commands.Result(false, "Unknown media button \"$action\".")
        }
        return Commands.Result(true)
    }
}
