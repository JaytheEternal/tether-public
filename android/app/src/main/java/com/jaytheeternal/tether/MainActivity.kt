package com.jaytheeternal.tether

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.TimePickerDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Tether's one screen, in Tether's colors (amber on dark green): a status card, what still needs
 * setting up (granted permissions fold away), then one card per area. Nothing here is reachable by Claude.
 */
class MainActivity : Activity() {
    private lateinit var prefs: Prefs
    private lateinit var root: LinearLayout
    private var showGranted = false

    private companion object {
        const val BG = 0xFF10241A.toInt()
        const val CARD = 0xFF1D3B2A.toInt()
        const val CARD_HI = 0xFF27503A.toInt()
        const val AMBER = 0xFFF2A65A.toInt()
        const val ON_AMBER = 0xFF1D3B2A.toInt()
        const val TEXT = 0xFFF3F1EA.toInt()
        const val MUTED = 0xFFB8C4BB.toInt()
        const val WARN = 0xFFFFB4A2.toInt()
        const val SAVE_FILE = 10
        const val OPEN_FILE = 11
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        actionBar?.hide()
        window.statusBarColor = BG
        window.navigationBarColor = BG
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(16), dp(16), dp(32)) }
        val scroll = ScrollView(this).apply { addView(root); isFillViewport = true; setBackgroundColor(BG) }
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            insets
        }
        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        Workers.schedule(this)
        Motion.register(this)
        runCatching { Alarms.check(this) }
        Sound.scheduleNightly(this)
        // Started from the app's own screen, so it may use the microphone for Hey Claude.
        TetherService.startFromApp(this)
        render()
    }

    // ---------- building blocks ----------

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()

    private fun text(s: String, size: Float = 15f, bold: Boolean = false, color: Int = TEXT) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setPadding(0, dp(4), 0, dp(4))
        setLineSpacing(0f, 1.15f)
    }

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }

    private fun card(title: String, subtitle: String? = null, build: LinearLayout.() -> Unit) {
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(CARD, 24)
            setPadding(dp(18), dp(14), dp(18), dp(16))
        }
        c.addView(text(title, 18f, true))
        if (subtitle != null) c.addView(text(subtitle, 13f, color = MUTED))
        c.build()
        root.addView(c, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })
    }

    private fun LinearLayout.toggle(label: String, value: Boolean, hint: String? = null, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(6), 0, dp(6)) }
        val words = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        words.addView(text(label, 15f, color = if (enabled) TEXT else MUTED))
        if (hint != null) words.addView(text(hint, 12f, color = MUTED))
        row.addView(words, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val sw = Switch(context).apply {
            isChecked = value
            isEnabled = enabled
            val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
            thumbTintList = ColorStateList(states, intArrayOf(AMBER, MUTED))
            trackTintList = ColorStateList(states, intArrayOf(0x99F2A65A.toInt(), 0x55FFFFFF))
            setOnCheckedChangeListener { _, v -> onChange(v); SyncEngine.requestFull() }
        }
        row.addView(sw)
        row.setOnClickListener { if (sw.isEnabled) sw.toggle() }
        addView(row)
    }

    private fun pill(label: String, filled: Boolean = true, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 14f
        setTextColor(if (filled) ON_AMBER else AMBER)
        background = if (filled) rounded(AMBER, 20) else GradientDrawable().apply { setStroke(dp(1), AMBER); cornerRadius = dp(20).toFloat() }
        stateListAnimator = null
        setPadding(dp(18), 0, dp(18), 0)
        minHeight = dp(40); minimumHeight = dp(40)
        setOnClickListener { onClick() }
    }

    private fun LinearLayout.buttons(vararg b: Button) {
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8), 0, 0) }
        b.forEachIndexed { i, btn ->
            row.addView(btn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)).apply { if (i > 0) marginStart = dp(8) })
        }
        addView(row)
    }

    /** A row of choices where one is picked, like Material's segmented buttons. */
    private fun LinearLayout.choice(options: List<Pair<String, String>>, current: String, onPick: (String) -> Unit) {
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8), 0, dp(4)) }
        options.forEachIndexed { i, (key, label) ->
            val picked = key == current
            row.addView(pill(label, picked) { onPick(key); render() }, LinearLayout.LayoutParams(0, dp(40), 1f).apply { if (i > 0) marginStart = dp(6) })
        }
        addView(row)
    }

    private fun open(intent: Intent) = runCatching { startActivity(intent) }
    private fun appSettings() = open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
    private fun time(min: Int) = DateFormat.getTimeFormat(this).format(Date(0).apply {
        val c = java.util.Calendar.getInstance(); c.set(java.util.Calendar.HOUR_OF_DAY, min / 60); c.set(java.util.Calendar.MINUTE, min % 60); time = c.timeInMillis
    })

    // ---------- the screen ----------

    @SuppressLint("BatteryLife")
    private fun render() {
        root.removeAllViews()
        root.addView(text("Tether", 30f, true, AMBER))
        root.addView(text("Your phone, connected to Claude.", 14f, color = MUTED))
        statusCard()
        setupCard()
        alarmsCard()
        connectionCard()
        drivingCard()
        wakeCard()
        soundCard()
        sharingCard()
        appsCard()
        backupCard()
        card("Widget") {
            addView(text("Long-press your home screen > Widgets > Tether for Claude's latest note; tap it to open Claude. To talk to Claude in one tap, add Claude Duet's own Talk widget or tile.", 13f, color = MUTED))
        }
        root.addView(View(this).apply { minimumHeight = dp(24) })
    }

    private fun statusCard() {
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(CARD_HI, 28)
            setPadding(dp(20), dp(16), dp(20), dp(18))
        }
        val synced = when {
            prefs.paused -> "Paused: nothing is sent and nothing runs"
            prefs.lastSyncOk == 0L -> "Not connected yet"
            else -> "Synced " + DateUtils.getRelativeTimeSpanString(prefs.lastSyncOk, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
        }
        c.addView(text(synced, 20f, true))
        val lines = mutableListOf<String>()
        if (prefs.liveLink && !prefs.paused) lines += if (TetherService.linkUp) "Live link connected: commands arrive in seconds" else "Live link connecting…"
        if (prefs.drivingOn) lines += "Driving since ${DateFormat.getTimeFormat(this).format(Date(prefs.drivingSince))}"
        if (WakeWord.listening) lines += "Listening for \"Hey Claude\""
        if (prefs.lostMode) lines += "Lost mode is on (Claude turned it on)"
        if (prefs.streamUntil > System.currentTimeMillis()) lines += "Stream mode until ${DateFormat.getTimeFormat(this).format(Date(prefs.streamUntil))}"
        lines.forEach { c.addView(text(it, 14f, color = MUTED)) }
        if (prefs.lastStatus.isNotBlank()) c.addView(text(prefs.lastStatus, 12f, color = MUTED))
        c.buttons(pill("Sync now") { syncNow() })
        if (prefs.lostMode) c.buttons(pill("I found it: turn off lost mode", false) {
            prefs.lostMode = false; TetherService.refresh(this); syncNow()
        })
        root.addView(c, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16) })
    }

    private data class Perm(val key: String, val label: String, val why: String, val ask: () -> Unit)

    @SuppressLint("BatteryLife", "InlinedApi")
    private fun setupCard() {
        val perms = Collectors.permissions(this)
        val list = buildList {
            add(Perm("notifications", "Notification access", "Required. If Android greys it out: Settings > Apps > Tether > ⋮ > Allow restricted settings.") {
                open(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            })
            if (Build.VERSION.SDK_INT >= 33) add(Perm("postNotifications", "Tether's own notifications", "For the alarm screen, notes Claude sends, and find my phone's Stop button.") {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
            })
            add(Perm("location", "Location", "Rough for weather; precise only to save where you parked.") {
                requestPermissions(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION), 1)
            })
            add(Perm("preciseLocation", "Precise location", "Used once as each drive ends, for where you parked.") {
                requestPermissions(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION), 1)
            })
            add(Perm("backgroundLocation", "Location all the time", "Pick \"Allow all the time\" so weather and parking work while the app is closed.") { appSettings() })
            add(Perm("motion", "Physical activity", "Spots a drive by motion when Uber Driver isn't open.") {
                requestPermissions(arrayOf(Manifest.permission.ACTIVITY_RECOGNITION), 4)
            })
            if (Build.VERSION.SDK_INT >= 31) add(Perm("bluetooth", "Nearby devices", "Spots a drive when your car's Bluetooth connects.") {
                requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 5)
            })
            add(Perm("microphone", "Microphone", "Only for \"Hey Claude\", heard on the phone. Audio never leaves it.") {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 6)
            })
            add(Perm("usage", "Usage access", "Screen time, and spotting Uber Driver on screen.") { open(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) })
            add(Perm("doNotDisturb", "Do Not Disturb access", "Do Not Disturb, the ringer, stream mode, and ringing through silence.") {
                open(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
            })
            add(Perm("openClockApp", "Display over other apps", "So the alarm screen, Clock alarms, timers and Hey Claude open without a tap.") {
                open(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            })
            add(Perm("callLog", "Call log", "Missed calls only, read-only.") { requestPermissions(arrayOf(Manifest.permission.READ_CALL_LOG), 3) })
            add(Perm("battery", "Unrestricted battery", "Keeps the live link and Hey Claude running.") {
                open(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            })
            if (Build.VERSION.SDK_INT >= 34) add(Perm("fullScreenAlarms", "Full-screen alarms", "Opens the alarm screen over your lock screen.") {
                open(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:$packageName")))
            })
            if (Build.VERSION.SDK_INT >= 31) add(Perm("exactAlarms", "Alarms and reminders", "So alarms ring and stream mode ends on time.") {
                open(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName")))
            })
        }
        val missing = list.filter { !perms.optBoolean(it.key) }
        val granted = list.size - missing.size
        card(if (missing.isEmpty()) "All set" else "Finish setting up", if (missing.isEmpty()) "Every permission is on." else "${missing.size} to go. Tap one to turn it on.") {
            for (p in missing) {
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    background = rounded(CARD_HI, 16)
                    setPadding(dp(14), dp(10), dp(14), dp(10))
                    setOnClickListener { p.ask() }
                }
                row.addView(text("○  ${p.label}", 15f, true))
                row.addView(text(p.why, 12f, color = MUTED))
                addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
            }
            if (granted > 0) {
                addView(text(if (showGranted) "▾  $granted granted" else "▸  $granted granted", 13f, color = AMBER).apply {
                    setPadding(0, dp(10), 0, dp(4))
                    setOnClickListener { showGranted = !showGranted; render() }
                })
                if (showGranted) list.filter { perms.optBoolean(it.key) }.forEach { p ->
                    addView(text("✓  ${p.label}", 13f, color = MUTED).apply { setOnClickListener { p.ask() } })
                }
            }
        }
    }

    private fun connectionCard() {
        val configured = prefs.token.length >= 32 && prefs.server.startsWith("http")
        var editing = !configured
        card("Connection", if (configured) Uri.parse(prefs.server).host ?: prefs.server else "Your Tether server and this phone's device token.") {
            val form = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; visibility = if (editing) View.VISIBLE else View.GONE }
            fun field(hint: String, value: String, password: Boolean) = EditText(context).apply {
                setText(value); this.hint = hint; setTextColor(TEXT); setHintTextColor(MUTED)
                inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_VARIATION_URI
                backgroundTintList = ColorStateList.valueOf(AMBER)
            }
            val server = field("https://tether.example.com", prefs.server, false)
            val token = field(if (prefs.token.isBlank()) "Device token (32+ characters)" else "Device token saved (paste to replace)", "", true)
            form.addView(server); form.addView(token)
            form.buttons(pill("Save and sync") {
                prefs.server = server.text.toString()
                if (token.text.isNotBlank()) prefs.token = token.text.toString()
                TetherService.startFromApp(this@MainActivity)
                syncNow()
            })
            addView(form)
            if (!editing) buttons(pill("Change", false) { editing = true; form.visibility = View.VISIBLE })
            toggle("Live link", prefs.liveLink, "Commands from Claude arrive in seconds. Shows a quiet notification while on.") {
                prefs.liveLink = it; TetherService.startFromApp(this@MainActivity)
            }
            toggle("Pause Tether", prefs.paused, "Send nothing and run nothing until you turn this off.") {
                prefs.paused = it; TetherService.refresh(this@MainActivity); render()
            }
        }
    }

    private fun drivingCard() {
        val sub = if (prefs.drivingOn) "Driving now. Claude holds anything that isn't urgent and sums it up after." else "While you drive, Claude holds anything that isn't urgent and sums it up after."
        card("Driving", sub) {
            choice(listOf("auto" to "Automatic", "on" to "On", "off" to "Off"), prefs.drivingMode) { prefs.drivingMode = it; syncNow() }
            val auto = prefs.drivingMode == "auto"
            addView(text("Automatic starts when Uber Driver is online or open, or by these:", 12f, color = MUTED))
            toggle("By motion", prefs.motionDriving, "When the phone senses it's in a moving car.", enabled = auto) {
                prefs.motionDriving = it; Motion.register(this@MainActivity)
            }
            val car = if (prefs.carAddress.isBlank()) "None picked" else prefs.carName.ifBlank { prefs.carAddress }
            toggle("By your car's Bluetooth", prefs.carAddress.isNotBlank(), car, enabled = auto) { on ->
                if (on) pickCar() else { prefs.carAddress = ""; prefs.carName = ""; render() }
            }
            toggle("Remember where I parked", prefs.rememberParking, "Saves the spot when a drive ends, so you can ask Claude.") { prefs.rememberParking = it }
            toggle("Pre-shift check", prefs.preShiftCheck, "Warns you about low battery or mobile data off when a drive starts.") { prefs.preShiftCheck = it }
        }
    }

    private fun pickCar() {
        val devices = Motion.pairedDevices(this)
        if (devices.isEmpty()) {
            if (!Motion.bluetoothAllowed(this) && Build.VERSION.SDK_INT >= 31) requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 5)
            else Toast.makeText(this, "Pair your phone with the car first, then pick it here.", Toast.LENGTH_LONG).show()
            render(); return
        }
        val entries = devices.entries.sortedBy { it.value.lowercase() }
        AlertDialog.Builder(this)
            .setTitle("Which one is your car?")
            .setItems(entries.map { it.value }.toTypedArray()) { _, i ->
                prefs.carAddress = entries[i].key; prefs.carName = entries[i].value; render()
            }
            .setOnCancelListener { render() }
            .show()
    }

    private fun wakeCard() {
        val ready = WakeWord.modelsPresent(this)
        val opens = when (prefs.wakeOpens) {
            WakeTarget.VOICE -> "your phone beeps and opens Claude's voice mode"
            WakeTarget.DUET -> "your phone beeps and opens Claude"
            else -> "your phone beeps and answers \"I'm here\""
        }
        val sub = when {
            !ready -> "This build has no Hey Claude model yet."
            WakeWord.listening -> "Listening now. Say \"Hey Claude\" and $opens."
            else -> "Say \"Hey Claude\" and $opens. Heard on the phone; audio never leaves it."
        }
        card("Hey Claude", sub) {
            choice(listOf("off" to "Off", "always" to "Always", "charging" to "Charging"), prefs.wakeMode) {
                prefs.wakeMode = it
                if (it != "off" && !WakeWord.micAllowed(this@MainActivity)) requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 6)
                TetherService.startFromApp(this@MainActivity)
            }
            addView(text("When it hears you", 13f, bold = true))
            choice(listOf(WakeTarget.VOICE to "Voice", WakeTarget.DUET to "Open Claude", WakeTarget.NONE to "Just beep"), prefs.wakeOpens) {
                prefs.wakeOpens = it; render()
            }
            if (prefs.wakeOpens != WakeTarget.NONE && !Settings.canDrawOverlays(this@MainActivity)) {
                addView(text("Turn on \"Display over other apps\" so Claude opens without a tap.", 12f, color = MUTED))
                buttons(pill("Turn it on", false) { open(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) })
            }
            if (ready) {
                addView(text("Learn my voice", 13f, bold = true))
                if (Voice.hasCheck(this@MainActivity)) {
                    val trained = DateUtils.getRelativeTimeSpanString(Voice.checkTrainedAt(this@MainActivity))
                    toggle("Check it's my voice", prefs.voiceCheck, "Learned $trained. Listens more closely, and takes a near miss only when it sounds like you. Turned away ${prefs.wakeBlocked} near misses so far.") {
                        prefs.voiceCheck = it; TetherService.refresh(this@MainActivity)
                    }
                    buttons(pill("Record or learn again", false) { open(Intent(this@MainActivity, VoiceActivity::class.java)) })
                } else {
                    addView(text("Record yourself saying \"Hey Claude\" 20 times so it hears you better in noise. About 5 minutes; recordings stay on this phone.", 12f, color = MUTED))
                    buttons(pill("Learn my voice", false) { open(Intent(this@MainActivity, VoiceActivity::class.java)) })
                }
            }
            addView(text("Lost mode: Claude can turn on listening when you've lost your phone; then it rings when it hears you. Always uses more battery than Charging.", 12f, color = MUTED))
            if (ready) {
                val levels = listOf(0.35f to "Hears more", 0.5f to "Balanced", 0.7f to "Fewer mistakes")
                val now = levels.minByOrNull { Math.abs(it.first - prefs.wakeThreshold) }!!.first
                choice(levels.map { it.first.toString() to it.second }, now.toString()) {
                    prefs.wakeThreshold = it.toFloat()
                    TetherService.refresh(this@MainActivity)
                }
            }
            buttons(pill("Test find my phone", false) { thread { Sound.ring(applicationContext, 5) } })
        }
    }

    private fun soundCard() {
        val streaming = prefs.streamUntil > System.currentTimeMillis()
        card("Stream mode", "Silences the phone for a stream (alarms still ring), then puts everything back.") {
            if (streaming) buttons(pill("Stop stream mode") { Sound.streamOff(this@MainActivity); syncNow() })
            else buttons(pill("Start for 2½ hours", false) { Sound.streamOn(this@MainActivity, 150); syncNow() })
            toggle("Every night", prefs.streamScheduleOn, "${time(prefs.streamStartMin)} to ${time(prefs.streamEndMin)}") {
                prefs.streamScheduleOn = it; Sound.scheduleNightly(this@MainActivity); render()
            }
            if (prefs.streamScheduleOn) buttons(
                pill("Starts ${time(prefs.streamStartMin)}", false) { pickTime(prefs.streamStartMin) { m -> prefs.streamStartMin = m } },
                pill("Ends ${time(prefs.streamEndMin)}", false) { pickTime(prefs.streamEndMin) { m -> prefs.streamEndMin = m } },
            )
        }
    }

    private fun alarmsCard() {
        val book = Alarms.read(this)
        card("Alarms", "Tether's own alarms. Full volume, vibration and a flashing light until you stop them. They ring without internet. The Clock app's alarms are separate.") {
            if (book.ringing != null) buttons(pill("Open the ringing alarm") { startActivity(Intent(this@MainActivity, AlarmActivity::class.java)) })
            if (!Alarms.canNotify(this@MainActivity) || !Alarms.fullScreen(this@MainActivity) || !Alarms.canBeExact(this@MainActivity))
                addView(text("Something alarms need is off. See the setup list above.", 13f, color = WARN))
            for (a in book.alarms.sortedWith(compareBy({ it.hour }, { it.minute }))) {
                val ways = listOfNotNull(repeatWords(a), if (a.stop == OwnAlarm.SUM) "sum to stop" else null, if (a.flash) null else "no light")
                toggle("${time(a.hour * 60 + a.minute)}  ${a.label}".trim(), a.on, ways.joinToString(", ")) { on ->
                    val date = if (a.repeats) "" else AlarmBook.nextDate(a.hour, a.minute, System.currentTimeMillis(), ZoneId.systemDefault())
                    alarmsChanged(Alarms.put(this@MainActivity, a.copy(on = on, date = date, at = 0)))
                }
                buttons(
                    pill("Delete", false) { Alarms.delete(this@MainActivity, a.id); alarmsChanged(null) },
                    pill(if (a.stop == OwnAlarm.SUM) "Hold to stop" else "Sum to stop", false) {
                        alarmsChanged(Alarms.put(this@MainActivity, a.copy(stop = if (a.stop == OwnAlarm.SUM) OwnAlarm.HOLD else OwnAlarm.SUM)))
                    },
                )
            }
            if (book.alarms.isEmpty()) addView(text("None yet. Add one here, or ask Claude.", 13f, color = MUTED))
            buttons(
                pill("Add an alarm") { addAlarm() },
                pill("Test in 10 seconds", false) {
                    Alarms.test(this@MainActivity)
                    Toast.makeText(this@MainActivity, "Lock your phone now. It will be loud.", Toast.LENGTH_LONG).show()
                },
            )
        }
    }

    private fun alarmsChanged(problem: String?) {
        if (problem != null) Toast.makeText(this, problem, Toast.LENGTH_LONG).show()
        syncNow()
        render()
    }

    private fun repeatWords(a: OwnAlarm): String = when {
        a.days == (1..7).toSet() -> "Every day"
        a.days == (1..5).toSet() -> "Weekdays"
        a.repeats -> a.days.sorted().joinToString(" ") { DayOfWeek.of(it).getDisplayName(TextStyle.SHORT, Locale.getDefault()) }
        else -> LocalDate.parse(a.date).format(DateTimeFormatter.ofPattern("EEE, MMM d"))
    }

    private fun addAlarm() {
        val now = LocalTime.now()
        TimePickerDialog(this, { _, h, m ->
            val names = DayOfWeek.entries.map { it.getDisplayName(TextStyle.FULL, Locale.getDefault()) }.toTypedArray()
            val picked = BooleanArray(7)
            AlertDialog.Builder(this).setTitle("Repeat on (none for once)")
                .setMultiChoiceItems(names, picked) { _, i, on -> picked[i] = on }
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save") { _, _ ->
                    val days = (1..7).filter { picked[it - 1] }.toSet()
                    val date = if (days.isEmpty()) AlarmBook.nextDate(h, m, System.currentTimeMillis(), ZoneId.systemDefault()) else ""
                    alarmsChanged(Alarms.put(this, OwnAlarm(Alarms.newId(), "", h, m, days, date)))
                }.show()
        }, now.hour, now.minute, DateFormat.is24HourFormat(this)).show()
    }

    private fun pickTime(current: Int, set: (Int) -> Unit) {
        TimePickerDialog(this, { _, h, m -> set(h * 60 + m); Sound.scheduleNightly(this); render() }, current / 60, current % 60, DateFormat.is24HourFormat(this)).show()
    }

    private fun sharingCard() {
        card("What Claude can see") {
            toggle("Rough location", prefs.shareLocation, "About 1 km, for weather and \"where am I\".") { prefs.shareLocation = it }
            toggle("Screen time", prefs.shareUsage) { prefs.shareUsage = it }
            toggle("What's playing", prefs.shareMedia, "And let Claude press play, pause and skip.") { prefs.shareMedia = it }
            toggle("Missed calls", prefs.shareCalls) { prefs.shareCalls = it; prefs.lastCallsSent = "" }
            toggle("Bank and payment notifications", prefs.bankAlerts, "Off by default. When on, pick each app below. Sign-in codes are always hidden.") {
                prefs.bankAlerts = it; render()
            }
        }
    }

    private fun appsCard() {
        card("Apps", "Apps appear after they post a notification. Password and authenticator apps are never shared. Chat and mail apps start off.") {
            val apps = prefs.seenApps().entries.sortedBy { it.value.lowercase() }
            if (apps.isEmpty()) addView(text("None yet.", 13f, color = MUTED))
            for ((pkg, label) in apps) {
                when (Filters.tier(pkg, label)) {
                    Filters.Tier.SECRET -> toggle(label, false, "Never shared", enabled = false) { }
                    Filters.Tier.BANK -> toggle(label, prefs.appAllowed(pkg, label), if (prefs.bankAlerts) "Bank or payments" else "Turn on bank notifications above first", enabled = prefs.bankAlerts) {
                        prefs.setAppAllowed(pkg, it)
                    }
                    else -> toggle(label, prefs.appAllowed(pkg, label)) { prefs.setAppAllowed(pkg, it) }
                }
            }
        }
    }

    private fun backupCard() {
        card("Backup", "Your settings and app choices. Never your device token.") {
            buttons(
                pill("Save to a file", false) {
                    startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/json").putExtra(Intent.EXTRA_TITLE, "tether-settings.json"), SAVE_FILE)
                },
                pill("Restore a file", false) {
                    startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/json"), OPEN_FILE)
                },
            )
            buttons(
                pill("Save to server", false) { background("Saved to your server") { Backup.toServer(it); null } },
                pill("Restore from server", false) {
                    background("Restored") { val n = Backup.fromServer(it); if (n < 0) "Nothing saved on the server yet" else null }
                },
            )
            val claude = EditText(context).apply {
                setText(prefs.claudePackage); setTextColor(TEXT); textSize = 13f
                backgroundTintList = ColorStateList.valueOf(AMBER)
                setOnFocusChangeListener { v, has -> if (!has) prefs.claudePackage = (v as EditText).text.toString().trim() }
            }
            addView(text("App the widget and Hey Claude open (empty: Claude Duet if installed)", 12f, color = MUTED).apply { setPadding(0, dp(12), 0, 0) })
            addView(claude)
        }
    }

    private fun background(done: String, work: (android.content.Context) -> String?) {
        thread {
            val msg = try { work(applicationContext) ?: done } catch (e: Exception) { "Didn't work: ${e.message}" }
            runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show(); render() }
        }
    }

    @Deprecated("Activity result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data ?: return
        if (resultCode != RESULT_OK) return
        when (requestCode) {
            SAVE_FILE -> background("Saved") { Backup.toFile(it, uri); null }
            OPEN_FILE -> background("Restored") { val n = Backup.fromFile(it, uri); "Restored $n settings" }
        }
    }

    private fun syncNow() {
        SyncEngine.requestFull()
        thread {
            SyncEngine.syncNow(applicationContext)
            runOnUiThread { render() }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 4) Motion.register(this)
        if (requestCode == 6) TetherService.startFromApp(this)
        render()
    }
}
