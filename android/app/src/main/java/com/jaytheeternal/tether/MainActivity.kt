package com.jaytheeternal.tether

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import kotlin.concurrent.thread

/**
 * Tether's one screen: where to connect, the permissions Android wants the user to grant themselves,
 * what to share, and which apps' notifications pass on. Nothing here is reachable by Claude.
 */
class MainActivity : Activity() {
    private lateinit var prefs: Prefs
    private lateinit var root: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        // Android 15+ draws apps edge to edge, under the status bar, the title bar and the navigation bar.
        // The screen has its own "Tether" heading, so the title bar goes; the bars' space becomes padding.
        actionBar?.hide()
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(16), dp(16), dp(24)) }
        val scroll = ScrollView(this).apply { addView(root); isFillViewport = true }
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
        render()
    }

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun text(s: String, size: Float = 15f, bold: Boolean = false) = TextView(this).apply {
        this.text = s; textSize = size; if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD); setPadding(0, dp(6), 0, dp(6))
    }
    private fun button(label: String, onClick: () -> Unit) = Button(this).apply { text = label; setOnClickListener { onClick() } }
    private fun open(intent: Intent) = runCatching { startActivity(intent) }

    @SuppressLint("BatteryLife")
    private fun render() {
        root.removeAllViews()
        val perms = Collectors.permissions(this)
        root.addView(text("Tether", 26f, true))
        root.addView(text("Passes the notifications you choose, your rough location, battery, screen time, missed calls and what's playing to Claude, and lets Claude clear notifications, send replies you approve, set Do Not Disturb, alarms and timers, and press play, pause and skip. Share anything to Tether from an app's Share menu to send it to Claude."))
        root.addView(text("Status: ${prefs.lastStatus}", 14f))

        // --- connection ---
        root.addView(text("Connection", 18f, true))
        val server = EditText(this).apply { setText(prefs.server); hint = "https://tether.example.com"; inputType = InputType.TYPE_TEXT_VARIATION_URI }
        val token = EditText(this).apply {
            hint = if (prefs.token.isBlank()) "Device token (32+ characters)" else "Device token saved (paste to replace)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        root.addView(server); root.addView(token)
        root.addView(button("Save and sync now") {
            prefs.server = server.text.toString()
            if (token.text.isNotBlank()) prefs.token = token.text.toString()
            syncNow()
        })

        // --- permissions ---
        root.addView(text("Permissions", 18f, true))
        fun perm(key: String, label: String, onClick: () -> Unit) {
            val on = perms.optBoolean(key)
            root.addView(button("${if (on) "✓" else "○"} $label") { onClick() }.apply { isEnabled = true })
        }
        perm("notifications", "Notification access (required)") { open(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
        root.addView(text("If Android greys this out: Settings > Apps > Tether > ⋮ (top right) > Allow restricted settings, then try again.", 12f))
        perm("location", "Rough location") { requestPermissions(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION), 1) }
        perm("backgroundLocation", "Location all the time (for weather while the app is closed)") {
            open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
        perm("usage", "Usage access (screen time)") { open(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }
        perm("doNotDisturb", "Do Not Disturb access") { open(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)) }
        perm("openClockApp", "Display over other apps (so alarms and timers set without a tap)") {
            open(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        perm("callLog", "Call log (missed calls only, read-only)") { requestPermissions(arrayOf(Manifest.permission.READ_CALL_LOG), 3) }
        if (Build.VERSION.SDK_INT >= 33) perm("postNotifications", "Tether's own notifications") {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        }
        val pm = getSystemService(PowerManager::class.java)
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            root.addView(button("○ Let Tether run in the background (battery)") {
                open(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            })
        }

        // --- sharing ---
        root.addView(text("Sharing", 18f, true))
        root.addView(check("Pause Tether (send nothing, run nothing)", prefs.paused) { prefs.paused = it })
        root.addView(check("Share rough location (about 1 km)", prefs.shareLocation) { prefs.shareLocation = it })
        root.addView(check("Share screen time", prefs.shareUsage) { prefs.shareUsage = it })
        root.addView(check("Share what's playing (and let Claude press play, pause and skip)", prefs.shareMedia) { prefs.shareMedia = it })
        root.addView(check("Share missed calls", prefs.shareCalls) { prefs.shareCalls = it; prefs.lastCallsSent = "" })

        // --- driving ---
        root.addView(text("Driving mode", 18f, true))
        root.addView(text("While it's on, Claude holds anything that isn't urgent and sums up what came in when the shift ends. " +
            "Automatic turns it on while Uber Driver is online or open (it needs notification access, and usage access helps).", 12f))
        root.addView(text(if (prefs.drivingOn) "Driving now (since ${android.text.format.DateFormat.getTimeFormat(this).format(java.util.Date(prefs.drivingSince))})" else "Not driving now", 14f))
        val modes = listOf("auto" to "Automatic (Uber Driver)", "on" to "On", "off" to "Off")
        root.addView(RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
            modes.forEach { (key, label) ->
                addView(RadioButton(this@MainActivity).apply { id = View.generateViewId(); text = label; isChecked = prefs.drivingMode == key; tag = key })
            }
            setOnCheckedChangeListener { group, checkedId ->
                prefs.drivingMode = group.findViewById<RadioButton>(checkedId).tag as String
                syncNow()
            }
        })

        // --- widget ---
        root.addView(text("Home screen widget", 18f, true))
        root.addView(text("Long-press your home screen > Widgets > Tether. It shows the note Claude last left you; tap the note to open Claude, tap the bottom line to sync now.", 12f))

        // --- apps ---
        root.addView(text("Apps", 18f, true))
        root.addView(text("Apps show up here after they post a notification. Banks, payments, password managers and code apps are never shared. Texts, chat and mail apps start off: turning one on shares other people's messages with Claude.", 12f))
        val apps = prefs.seenApps().entries.sortedBy { it.value.lowercase() }
        if (apps.isEmpty()) root.addView(text("None yet.", 13f))
        for ((pkg, label) in apps) {
            val never = Filters.isNever(pkg, label)
            root.addView(check(if (never) "$label (never shared)" else label, prefs.appAllowed(pkg, label)) { prefs.setAppAllowed(pkg, it) }.apply {
                isEnabled = !never
            })
        }
        root.addView(View(this).apply { minimumHeight = dp(40) })
    }

    private fun check(label: String, value: Boolean, onChange: (Boolean) -> Unit) = CheckBox(this).apply {
        text = label; isChecked = value
        setOnCheckedChangeListener { _, v -> onChange(v); SyncEngine.requestFull() }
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
        render()
    }
}
