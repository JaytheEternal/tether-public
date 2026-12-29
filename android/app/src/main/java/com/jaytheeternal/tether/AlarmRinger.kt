package com.jaytheeternal.tether

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.Log
import kotlin.math.PI
import kotlin.math.sign
import kotlin.math.sin

/**
 * Rings: full alarm volume, a sound made by Tether itself (so no ringtone file can be missing), strong
 * vibration, and a flashing light. It goes on until it is stopped: on the alarm screen, from the
 * notification, or by Claude. Every part starts on its own, so one failing never holds back the others.
 */
object AlarmRinger {
    private const val TAG = "TetherAlarms"
    const val ID = 4105
    private const val LOOK_MS = 2_000L

    @Volatile var active = false
        private set
    /** The alarm screen closes itself when this is called. */
    @Volatile var onStopped: (() -> Unit)? = null

    private var thread: HandlerThread? = null
    private var h: Handler? = null
    private var wake: PowerManager.WakeLock? = null
    private var track: AudioTrack? = null
    private var player: MediaPlayer? = null
    private var focus: AudioFocusRequest? = null
    private var lastHead = -1
    private var stuck = 0
    private var looks = 0
    private var torchId: String? = null
    private var torchOn = false

    private val attrs: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()

    /** Starts ringing what Alarms has written down as ringing. Safe to call again while it rings. */
    @Synchronized
    fun start(context: Context) {
        val app = context.applicationContext ?: context
        val r = Alarms.read(app).ringing ?: return
        if (!active) {
            active = true
            looks = 0
            runCatching {
                wake = app.getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tether:alarm").apply { setReferenceCounted(false); acquire() }
            }
            Alarms.guard(app, true)
            // Finding the phone uses the same volume; it has done its job once an alarm rings.
            if (Alarms.unlocked(app)) runCatching { if (Sound.ringing) Sound.stopRing(app) }
            part("volume") { saveAndRaise(app) }
            part("sound") { sound(app) }
            part("vibration") { vibrate(app) }
            val t = HandlerThread("tether-alarm").also { it.start() }
            thread = t
            h = Handler(t.looper).also { handler ->
                handler.postDelayed(object : Runnable {
                    override fun run() { if (active) { look(app); handler.postDelayed(this, LOOK_MS) } }
                }, LOOK_MS)
                if (r.flash) handler.post(object : Runnable {
                    override fun run() { if (active) { torch(app, !torchOn); handler.postDelayed(this, 500) } }
                })
            }
        }
        part("notification") { Notify.post(app, ID, notification(app, r)) }
        // The service keeps Android from ending the app. The sound is already on if it can't start.
        part("service") { app.startForegroundService(Intent(app, AlarmService::class.java)) }
        screen(app)
    }

    /** Ends the ringing and puts volume and Do Not Disturb back. */
    @Synchronized
    fun stop(context: Context, how: String) {
        val app = context.applicationContext ?: context
        val was = Alarms.change(app) { it.stopRinging(System.currentTimeMillis(), how) }
        val wasActive = active
        active = false
        thread?.quitSafely(); thread = null; h = null
        Alarms.guard(app, false)
        part("sound off") { track?.pause(); track?.release() }
        track = null
        part("player off") { player?.release() }
        player = null
        part("vibration off") { vibrator(app).cancel() }
        part("light off") { torch(app, false) }
        part("focus") { focus?.let { app.getSystemService(AudioManager::class.java).abandonAudioFocusRequest(it) } }
        focus = null
        if (was || wasActive) putBack(app)
        part("notification off") { app.getSystemService(NotificationManager::class.java).cancel(ID) }
        // Not stopService: Android crashes an app whose service is stopped before it has shown its notification.
        // One that hasn't started yet sees that nothing rings any more and ends itself.
        part("service off") { AlarmService.running?.end() }
        onStopped?.invoke()
        part("wake lock") { wake?.release() }
        wake = null
        if (was && Alarms.unlocked(app)) SyncEngine.syncAsync(app)
    }

    /** Volume and Do Not Disturb as they were before the ringing. */
    fun putBack(app: Context) {
        val old = Alarms.change(app) { b -> (b.oldVolume to b.oldFilter).also { b.oldVolume = -1; b.oldFilter = -1 } }
        if (old.first >= 0) part("volume back") {
            app.getSystemService(AudioManager::class.java).setStreamVolume(AudioManager.STREAM_ALARM, old.first, 0)
        }
        if (old.second >= 0) part("do not disturb back") {
            app.getSystemService(NotificationManager::class.java).setInterruptionFilter(old.second)
        }
    }

    private fun part(what: String, block: () -> Unit) {
        try { block() } catch (e: Exception) { Log.w(TAG, "$what failed", e) }
    }

    // ---------- sound ----------

    private fun saveAndRaise(app: Context) {
        val am = app.getSystemService(AudioManager::class.java)
        val nm = app.getSystemService(NotificationManager::class.java)
        val volume = am.getStreamVolume(AudioManager.STREAM_ALARM)
        // Total silence mutes alarms as well. Before Android 15 Tether may lift it to "alarms only".
        val filter = nm.currentInterruptionFilter
        val lift = filter == NotificationManager.INTERRUPTION_FILTER_NONE && nm.isNotificationPolicyAccessGranted
        Alarms.change(app) { b ->
            if (b.oldVolume < 0) b.oldVolume = volume // kept from the first start when the app was ended mid-ring
            if (b.oldFilter < 0 && lift) b.oldFilter = filter
        }
        if (lift) part("do not disturb") { nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALARMS) }
        raise(am)
        val f = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setAudioAttributes(attrs).build()
        focus = f
        am.requestAudioFocus(f)
    }

    private fun raise(am: AudioManager) {
        val max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
        if (am.getStreamVolume(AudioManager.STREAM_ALARM) < max) am.setStreamVolume(AudioManager.STREAM_ALARM, max, 0)
    }

    private fun sound(app: Context) {
        try {
            val pcm = tone()
            val t = AudioTrack.Builder().setAudioAttributes(attrs)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.size * 2).build()
            check(t.write(pcm, 0, pcm.size) == pcm.size) { "the sound didn't load" }
            t.setLoopPoints(0, pcm.size, -1)
            t.setVolume(AudioTrack.getMaxVolume())
            t.play()
            check(t.playState == AudioTrack.PLAYSTATE_PLAYING) { "the sound didn't start" }
            track = t
            lastHead = -1
            stuck = 0
        } catch (e: Exception) {
            Log.w(TAG, "own sound failed, using the phone's alarm sound", e)
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM) ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            player = MediaPlayer().apply {
                setAudioAttributes(attrs); setDataSource(app, uri); isLooping = true; setVolume(1f, 1f); prepare(); start()
            }
        }
    }

    private const val RATE = 44_100

    /**
     * Two seconds, repeated: four low beeps (520 Hz square wave, the pitch found best at waking heavy
     * sleepers), then four high ones (about 3 kHz, where phone speakers are loudest).
     */
    fun tone(): ShortArray {
        val out = ShortArray(RATE * 2)
        for (i in out.indices) {
            val t = i.toDouble() / RATE
            val slot = t % 0.25
            if (slot >= 0.18) continue
            val edge = minOf(1.0, slot / 0.004, (0.18 - slot) / 0.004) // no clicks
            val v = if (t < 1.0) sign(sin(2 * PI * 520 * t)) * 0.95 else sin(2 * PI * (if ((t * 4).toInt() % 2 == 0) 2800 else 3200) * t)
            out[i] = (v * edge * 32_000).toInt().toShort()
        }
        return out
    }

    /** Every two seconds: full volume again if it was turned down, sound again if it stopped, vibration again. */
    @Synchronized
    private fun look(app: Context) {
        if (!active) return
        looks++
        val am = app.getSystemService(AudioManager::class.java)
        part("volume check") { raise(am) }
        part("sound check") {
            val t = track
            val fine = if (t != null) {
                val head = t.playbackHeadPosition
                stuck = if (head == lastHead) stuck + 1 else 0
                lastHead = head
                t.playState == AudioTrack.PLAYSTATE_PLAYING && stuck < 2
            } else player?.isPlaying == true
            if (!fine) {
                runCatching { track?.release() }; track = null
                runCatching { player?.release() }; player = null
                sound(app)
            }
            // In someone's ear during a phone call: quieter for the first 20 seconds only.
            val quiet = am.mode == AudioManager.MODE_IN_CALL && looks <= 10
            track?.setVolume(if (quiet) 0.1f else AudioTrack.getMaxVolume())
        }
        if (looks % 5 == 0) part("vibration check") { vibrate(app) }
        if (looks % 15 == 0) Alarms.guard(app, true)
    }

    // ---------- vibration and light ----------

    private fun vibrator(app: Context): Vibrator =
        if (Build.VERSION.SDK_INT >= 31) app.getSystemService(VibratorManager::class.java).defaultVibrator
        else @Suppress("DEPRECATION") app.getSystemService(Vibrator::class.java)

    private fun vibrate(app: Context) {
        val e = VibrationEffect.createWaveform(longArrayOf(0, 800, 200, 800, 200, 300, 100, 300, 100, 300, 500), intArrayOf(0, 255, 0, 255, 0, 255, 0, 255, 0, 255, 0), 0)
        if (Build.VERSION.SDK_INT >= 33) vibrator(app).vibrate(e, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM))
        else @Suppress("DEPRECATION") vibrator(app).vibrate(e, attrs)
    }

    /** One flash a second: easy to see through closed eyes and well under the rate that can set off seizures. */
    @Synchronized
    private fun torch(app: Context, on: Boolean) {
        if (on && !active) return
        if (!on && !torchOn && torchId == null) return
        runCatching {
            val cm = app.getSystemService(CameraManager::class.java)
            val id = torchId ?: cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true } ?: return
            torchId = id
            cm.setTorchMode(id, on) // fails while another app holds the camera; tried again half a second later
        }
        torchOn = on
    }

    // ---------- screen and notification ----------

    private fun screenIntent(app: Context) = Intent(app, AlarmActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION)

    /** On a locked phone the notification opens the screen; this opens it over other apps while the phone is in use. */
    private fun screen(app: Context) {
        if (Settings.canDrawOverlays(app)) BackgroundLaunch.start(app, screenIntent(app)) { e -> if (e != null) Log.w(TAG, "alarm screen: $e") }
        else part("alarm screen") { app.startActivity(screenIntent(app)) }
    }

    fun notification(app: Context, r: Ringing): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(app, 1, screenIntent(app), flags)
        val stop = PendingIntent.getBroadcast(app, 1, Intent(app, AlarmReceiver::class.java).setAction(AlarmReceiver.STOP), flags)
        val b = Notification.Builder(app, Notify.ALARMS)
            .setSmallIcon(R.drawable.ic_stat_tether)
            .setContentTitle(r.label.ifBlank { "Alarm" })
            .setContentText("${Alarms.time(r.due)}. Tap to stop it.")
            .setCategory(Notification.CATEGORY_ALARM)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setContentIntent(open)
            .setFullScreenIntent(open, true)
        if (Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        if (r.stop != OwnAlarm.SUM) b.addAction(Notification.Action.Builder(null, "Stop", stop).build())
        return b.build()
    }
}

/** Keeps the app alive while an alarm rings. The ringing itself is AlarmRinger's. */
class AlarmService : Service() {
    companion object { @Volatile var running: AlarmService? = null; private set }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() { running = null; super.onDestroy() }

    fun end() { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Notify.channels(this)
        val r = Alarms.read(this).ringing
        val n = AlarmRinger.notification(this, r ?: Ringing(emptyList(), "", OwnAlarm.HOLD, false, 0, System.currentTimeMillis()))
        try {
            // "systemExempted" is Android's type for apps that hold the exact-alarm permission and ring alarms.
            if (Build.VERSION.SDK_INT >= 34) startForeground(AlarmRinger.ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
            else startForeground(AlarmRinger.ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } catch (e: Exception) {
            Log.w("TetherAlarms", "service type refused, trying the other", e)
            runCatching { startForeground(AlarmRinger.ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK) }
        }
        running = this
        // Read again: it may have been stopped a moment ago, on another thread.
        if (Alarms.read(this).ringing == null) { end(); return START_NOT_STICKY }
        // Android ended the app and brought the service back: ring on.
        if (!AlarmRinger.active) AlarmRinger.start(this)
        return START_STICKY
    }
}
