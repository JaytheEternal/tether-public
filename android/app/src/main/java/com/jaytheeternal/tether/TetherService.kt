package com.jaytheeternal.tether

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.net.ConnectivityManager
import android.net.Network
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.tts.TextToSpeech
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit

/**
 * The one foreground service. It keeps the live link open (a WebSocket to the server, so Claude's
 * commands arrive in seconds instead of at the next 15-minute check-in), listens for "Hey Claude"
 * when that's on, and keeps the phone awake while it rings. When none of those is needed it stops.
 *
 * Android only lets a service use the microphone if it was started while Tether was on screen, so
 * the app starts it with the microphone type; after a restart it comes back without it until the
 * app is opened once.
 */
class TetherService : Service() {
    companion object {
        private const val ID = 4100
        private const val ACTION_FROM_APP = "com.jaytheeternal.tether.FROM_APP"
        @Volatile var running = false
            private set
        /** Whether this run of the service holds the microphone type. */
        @Volatile var micHeld = false
            private set
        @Volatile var linkUp = false
            private set
        @Volatile private var instance: TetherService? = null

        private fun configured(prefs: Prefs) = prefs.token.length >= 32 && prefs.server.startsWith("http")

        fun wanted(context: Context): Boolean {
            val prefs = Prefs(context)
            if (prefs.paused) return Sound.ringing
            return Sound.ringing || (prefs.liveLink && configured(prefs)) || prefs.wakeMode != "off" || prefs.lostMode
        }

        /** From the app's own screen: may take the microphone. */
        fun startFromApp(context: Context) {
            if (!wanted(context)) { refresh(context); return }
            runCatching { context.startForegroundService(Intent(context, TetherService::class.java).setAction(ACTION_FROM_APP)) }
        }

        /** From anywhere else: starts, updates or stops the service to match the settings. */
        fun refresh(context: Context) {
            val app = context.applicationContext
            val live = instance
            if (wanted(app) && live != null) {
                // Already running: update it in place. Starting it again from the background makes Android
                // check the microphone again, and from the background that check fails.
                Handler(Looper.getMainLooper()).post { live.reapply() }
            } else if (wanted(app)) {
                // Starting from the background can be refused; the 15-minute check-in still runs.
                runCatching { app.startForegroundService(Intent(app, TetherService::class.java)) }
            } else if (running) {
                app.stopService(Intent(app, TetherService::class.java))
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val client = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).build()
    private var socket: WebSocket? = null
    private var backoffMs = 5_000L
    private var wake: WakeWord? = null
    private var tts: TextToSpeech? = null
    /** Listening stops until then after a wake opens Claude, so Claude's voice mode gets the mic. */
    private var wakePausedUntil = 0L
    /** The settings the running listener started with; a change restarts it (it reads them once). */
    private var wakeConfig = ""
    private var charging = false

    private val ping = object : Runnable {
        override fun run() {
            val ok = socket?.send("ping") ?: false
            if (!ok) reconnectSoon(0)
            main.postDelayed(this, 50_000)
        }
    }
    private val reconnect = Runnable { connect() }

    private val power = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { charging = i.action == Intent.ACTION_POWER_CONNECTED; applyWake() }
    }
    private val network = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(n: Network) { main.post { if (!linkUp) reconnectSoon(1_000) } }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        instance = this
        Notify.channels(this)
        charging = isCharging()
        registerReceiver(power, IntentFilter().apply { addAction(Intent.ACTION_POWER_CONNECTED); addAction(Intent.ACTION_POWER_DISCONNECTED) })
        runCatching { getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(network) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val fromApp = intent?.action == ACTION_FROM_APP
        goForeground(fromApp)
        if (!wanted(this)) { stopSelf(); return START_NOT_STICKY }
        applyLink()
        applyWake()
        return START_STICKY
    }

    /** Settings changed while running: stop if no longer wanted, else match the link and the listener to them. */
    private fun reapply() {
        if (!wanted(this)) { stopSelf(); return }
        applyLink()
        applyWake()
    }

    private fun goForeground(fromApp: Boolean) {
        val n = Notification.Builder(this, Notify.SERVICE)
            .setSmallIcon(R.drawable.ic_stat_tether)
            .setContentTitle("Tether is connected")
            .setContentText(summary())
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT < 34) { startForeground(ID, n); micHeld = WakeWord.micAllowed(this); return }
        val wantMic = (fromApp || micHeld) && WakeWord.micAllowed(this)
        val base = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        try {
            startForeground(ID, n, if (wantMic) base or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else base)
            micHeld = wantMic
        } catch (e: Exception) {
            startForeground(ID, n, base)
            micHeld = false
        }
    }

    private fun summary(): String {
        val prefs = Prefs(this)
        val parts = mutableListOf<String>()
        if (prefs.liveLink) parts += "Live link on"
        if (WakeWord.listening) parts += "listening for Hey Claude"
        if (prefs.lostMode) parts += "lost mode"
        return parts.joinToString(", ").ifBlank { "Running" }
    }

    // ---- live link ----

    private fun applyLink() {
        val prefs = Prefs(this)
        val want = prefs.liveLink && !prefs.paused && configured(prefs)
        if (want && socket == null) connect()
        if (!want) closeLink()
    }

    private fun connect() {
        main.removeCallbacks(reconnect)
        val prefs = Prefs(this)
        if (!prefs.liveLink || prefs.paused || !configured(prefs) || socket != null) return
        val req = Request.Builder()
            .url("${prefs.server}/device/live")
            .header("Authorization", "Bearer ${prefs.token}")
            .build()
        socket = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                main.post {
                    linkUp = true
                    backoffMs = 5_000
                    ws.send("hello")
                    main.removeCallbacks(ping)
                    main.postDelayed(ping, 50_000)
                }
                SyncEngine.syncAsync(this@TetherService)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (text == "sync") SyncEngine.syncAsync(this@TetherService)
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) { ws.close(1000, null) }
            override fun onClosed(ws: WebSocket, code: Int, reason: String) { dropped(ws, code == 1008 || code == 4001) }
            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) { dropped(ws, response?.code == 401) }
        })
    }

    private fun dropped(ws: WebSocket, badToken: Boolean) {
        main.post { droppedOnMain(ws, badToken) }
    }

    private fun droppedOnMain(ws: WebSocket, badToken: Boolean) {
        if (socket !== ws) return
        socket = null
        linkUp = false
        main.removeCallbacks(ping)
        // A wrong token won't fix itself: wait for the 15-minute check-in to say so instead of hammering.
        reconnectSoon(if (badToken) 15 * 60_000L else backoffMs)
        backoffMs = (backoffMs * 2).coerceAtMost(5 * 60_000L)
    }

    private fun reconnectSoon(delay: Long) {
        socket?.cancel()
        socket = null
        linkUp = false
        main.removeCallbacks(reconnect)
        main.postDelayed(reconnect, delay)
    }

    private fun closeLink() {
        main.removeCallbacks(reconnect)
        main.removeCallbacks(ping)
        socket?.close(1000, null)
        socket = null
        linkUp = false
    }

    // ---- Hey Claude ----

    private fun isCharging(): Boolean {
        val b = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val s = b?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        return s == BatteryManager.BATTERY_STATUS_CHARGING || s == BatteryManager.BATTERY_STATUS_FULL
    }

    private fun applyWake() {
        val prefs = Prefs(this)
        val set = prefs.lostMode || prefs.wakeMode == "always" || (prefs.wakeMode == "charging" && charging)
        // The mic stays open whenever Hey Claude is on at all, also off the charger in charging mode and while a
        // wake has Claude open (see pauseWake): a mic Tether lets go of and opens again from the background,
        // Android hands only silence. Off the charger the models just don't run, which is where the battery goes.
        val enabled = prefs.lostMode || prefs.wakeMode != "off"
        val want = enabled && !prefs.paused && !Voice.recorderOpen && WakeWord.canListen(this)
        val config = "${prefs.wakeThreshold}|${Voice.signature(this)}"
        if (want && wake != null && config != wakeConfig) { wake?.stop(); wake = null }
        if (want && wake == null) {
            wakeConfig = config
            wake = WakeWord(this) { main.post { heard() } }.also { it.start() }
        }
        if (!want) { wake?.stop(); wake = null }
        wake?.active = set
        // After an update or a restart, Android only lets Tether take the mic once its screen has been opened.
        val needsOpen = enabled && !prefs.paused && !TetherService.micHeld && WakeWord.modelsPresent(this) && WakeWord.micAllowed(this)
        if (needsOpen) {
            Notify.post(
                this, 4104,
                Notification.Builder(this, Notify.TETHER)
                    .setSmallIcon(R.drawable.ic_stat_tether)
                    .setContentTitle("Hey Claude is off")
                    .setContentText("Open Tether once to turn it back on. Android asks for this after an update or a restart.")
                    .setContentIntent(PendingIntent.getActivity(this, 4104, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
                    .setOnlyAlertOnce(true)
                    .setAutoCancel(true)
                    .build(),
            )
        } else {
            getSystemService(android.app.NotificationManager::class.java).cancel(4104)
        }
    }

    private fun heard() {
        val prefs = Prefs(this)
        // Right after a wake opens Claude, or while the phone rings, Tether goes on listening but takes no wake.
        if (!prefs.lostMode && System.currentTimeMillis() < wakePausedUntil) return
        if (Sound.ringing || AlarmRinger.active) return
        prefs.wakeHeardAt = System.currentTimeMillis()
        if (prefs.lostMode) {
            // Lost: say "I'm here", then ring until found.
            prefs.wakeResult = "rang (lost mode)"
            speak("I'm here")
            main.postDelayed({ Sound.ring(this, 120) }, 1_500)
            SyncEngine.syncAsync(this)
            return
        }
        // Always make a sound, so a wake helps find the phone even when nothing opens.
        Beep.play(this)
        val voice = if (prefs.wakeOpens == WakeTarget.VOICE) WakeTarget.voiceIntent(this) else null
        val intent = when (prefs.wakeOpens) {
            WakeTarget.VOICE -> voice ?: ClaudeLauncher.intent(this)
            WakeTarget.DUET -> ClaudeLauncher.intent(this)
            else -> null
        }
        if (intent == null) {
            prefs.wakeResult = "answered (opening is off)"
            main.postDelayed({ speak("I'm here") }, 600)
            SyncEngine.syncAsync(this)
            return
        }
        val what = if (voice != null) "Claude voice" else "Claude"
        // Go through WakeActivity, which shows over the lock screen and asks for the unlock before opening Claude.
        val wakeScreen = WakeActivity.intent(this, intent, what)
        ScreenOn.brief(this)
        pauseWake(60_000)
        // Let the beep play before the other app takes the sound.
        main.postDelayed({
            BackgroundLaunch.start(this, wakeScreen) { error ->
                if (error == null) {
                    // WakeActivity records whether Claude opened or the unlock was cancelled.
                    prefs.wakeResult = "showing the unlock prompt for $what"
                } else {
                    prefs.wakeResult = "couldn't open $what: $error"
                    resumeWake()
                    Notify.post(
                        this, 4103,
                        Notification.Builder(this, Notify.TETHER)
                            .setSmallIcon(R.drawable.ic_stat_tether)
                            .setContentTitle("Heard \"Hey Claude\"")
                            .setContentText("Tap to open $what. Turn on \"Display over other apps\" for Tether to skip this tap.")
                            .setContentIntent(PendingIntent.getActivity(this, 4103, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
                            .setAutoCancel(true)
                            .setTimeoutAfter(60_000)
                            .build(),
                    )
                }
                SyncEngine.syncAsync(this)
            }
        }, 1_000)
    }

    private val resume = Runnable { resumeWake() }

    private fun pauseWake(ms: Long) {
        // Only ignore wakes: the mic stays open, since Android silences a mic opened again from the background.
        wakePausedUntil = System.currentTimeMillis() + ms
        main.removeCallbacks(resume)
        main.postDelayed(resume, ms + 200)
    }

    private fun resumeWake() {
        wakePausedUntil = 0
        main.removeCallbacks(resume)
        applyWake()
    }

    private fun speak(text: String) {
        val t = tts
        if (t != null) { t.speak(text, TextToSpeech.QUEUE_FLUSH, null, "here"); return }
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "here")
            }
        }
    }

    override fun onDestroy() {
        running = false
        instance = null
        micHeld = false
        closeLink()
        main.removeCallbacks(resume)
        wake?.stop(); wake = null
        tts?.shutdown(); tts = null
        runCatching { unregisterReceiver(power) }
        runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(network) }
        client.dispatcher.executorService.shutdown()
        super.onDestroy()
    }
}
