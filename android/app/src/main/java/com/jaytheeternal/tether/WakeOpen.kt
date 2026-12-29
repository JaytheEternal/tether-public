package com.jaytheeternal.tether

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import org.json.JSONObject

/**
 * Opens an app from the background. Android only lets a background app start an activity while it shows
 * something on screen, so this puts up a 1x1 overlay first ("Display over other apps"), starts the activity,
 * then takes the overlay down. [done] gets null when it opened, or the reason it didn't. Runs on the main thread.
 */
object BackgroundLaunch {
    private val main = Handler(Looper.getMainLooper())

    fun start(context: Context, intent: Intent, done: (String?) -> Unit) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (!Settings.canDrawOverlays(context)) { done("\"Display over other apps\" is off for Tether"); return }
        main.post {
            val wm = context.getSystemService(WindowManager::class.java)
            val view = View(context)
            try {
                wm.addView(
                    view,
                    WindowManager.LayoutParams(
                        1, 1, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                        PixelFormat.TRANSLUCENT,
                    ),
                )
            } catch (e: Exception) {
                done(e.message ?: "couldn't show the overlay")
                return@post
            }
            // Android 15 only counts the overlay once it is actually on screen: give it a frame or two.
            main.postDelayed({
                var error: String? = null
                try {
                    context.startActivity(intent)
                } catch (e: Exception) {
                    error = e.message ?: "couldn't open the app"
                } finally {
                    main.postDelayed({ runCatching { wm.removeView(view) } }, 1500)
                }
                done(error)
            }, 150)
        }
    }
}

/** What a "Hey Claude" wake opens: Claude's voice mode (the same as holding the power button), Claude Duet, or nothing. */
object WakeTarget {
    const val VOICE = "voice"
    const val DUET = "duet"
    const val NONE = "none"

    private const val CLAUDE_APP = "com.anthropic.claude"

    /** The default assistant's package, as the system records it, when the phone lets Tether read it. */
    fun assistantPackage(context: Context): String? {
        val cr = context.contentResolver
        for (key in listOf("assistant", "voice_interaction_service")) {
            val v = runCatching { Settings.Secure.getString(cr, key) }.getOrNull()
            if (!v.isNullOrBlank()) return ComponentName.unflattenFromString(v)?.packageName ?: v.substringBefore('/')
        }
        return null
    }

    /**
     * The voice intent to start, aimed at one app so no chooser shows: first the default assistant,
     * then the Claude app. Tries "voice command" before "assist", since that one opens listening straight away.
     */
    fun voiceIntent(context: Context): Intent? {
        val pm = context.packageManager
        val wanted = listOfNotNull(assistantPackage(context), CLAUDE_APP).distinct()
        for (pkg in wanted) {
            for (action in listOf(Intent.ACTION_VOICE_COMMAND, Intent.ACTION_ASSIST)) {
                val hit = pm.queryIntentActivities(Intent(action).setPackage(pkg), PackageManager.MATCH_DEFAULT_ONLY).firstOrNull()
                    ?: continue
                return Intent(action).setComponent(ComponentName(hit.activityInfo.packageName, hit.activityInfo.name))
            }
        }
        return null
    }

    /** For the phone report: which app a wake would open, so Claude can tell the user what to expect. */
    fun describe(context: Context): JSONObject {
        val voice = voiceIntent(context)
        return JSONObject()
            .put("opens", Prefs(context).wakeOpens)
            .put("assistant", assistantPackage(context) ?: JSONObject.NULL)
            .put("voice", voice?.let { "${it.component?.packageName} (${it.action?.substringAfterLast('.')})" } ?: JSONObject.NULL)
            .put("overlay", Settings.canDrawOverlays(context))
    }
}

object Beep {
    /**
     * A short two-tone beep, played twice, on the alarm sound so it plays even with the ringer on silent.
     * The alarm volume goes up to at least 60% for the beep, then back to where it was: at a low alarm
     * volume the beep was too quiet to hear, which is no help when looking for the phone.
     */
    fun play(context: Context) {
        val am = context.getSystemService(AudioManager::class.java)
        val before = am.getStreamVolume(AudioManager.STREAM_ALARM)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
        val loud = (max * 3 + 4) / 5
        val raised = before < loud && runCatching { am.setStreamVolume(AudioManager.STREAM_ALARM, loud, 0) }.isSuccess
        val tone = runCatching { ToneGenerator(AudioManager.STREAM_ALARM, ToneGenerator.MAX_VOLUME) }.getOrNull()
        val main = Handler(Looper.getMainLooper())
        tone?.startTone(ToneGenerator.TONE_PROP_BEEP2, 350)
        main.postDelayed({ tone?.startTone(ToneGenerator.TONE_PROP_BEEP2, 350) }, 450)
        main.postDelayed({
            tone?.release()
            if (raised) runCatching { am.setStreamVolume(AudioManager.STREAM_ALARM, before, 0) }
        }, 1_000)
    }
}

object ScreenOn {
    /** Lights the screen for a few seconds so whatever opens is visible. A locked phone still needs unlocking. */
    @Suppress("DEPRECATION")
    fun brief(context: Context) {
        val pm = context.getSystemService(PowerManager::class.java)
        if (pm.isInteractive) return
        runCatching {
            pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "tether:wake")
                .acquire(10_000)
        }
    }
}
