package com.jaytheeternal.tether

import android.animation.ArgbEvaluator
import android.app.Activity
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.random.Random

/**
 * What you see while an alarm rings, over the lock screen. Holding the button stops it. An alarm set to
 * "sum" asks for a sum first, but a ten-second hold always works too, so there is always a way to stop it.
 * Usable before the first unlock after a restart, so it never touches Prefs.
 */
class AlarmActivity : Activity() {
    private val h = Handler(Looper.getMainLooper())
    private lateinit var root: LinearLayout
    private lateinit var clock: TextView
    private var question: TextView? = null
    private var typed = ""
    private var a = 0
    private var b = 0
    private val closer: () -> Unit = { h.post { finishAndRemoveTask() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.attributes = window.attributes.apply { screenBrightness = 1f }
        AlarmRinger.onStopped = closer
        build()
    }

    override fun onNewIntent(intent: android.content.Intent?) {
        super.onNewIntent(intent)
        build()
    }

    override fun onDestroy() {
        h.removeCallbacksAndMessages(null)
        if (AlarmRinger.onStopped === closer) AlarmRinger.onStopped = null
        super.onDestroy()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun label(s: String, size: Float, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
    }

    private fun build() {
        h.removeCallbacksAndMessages(null)
        val r = Alarms.read(this).ringing ?: run { finishAndRemoveTask(); return }
        val sum = r.stop == OwnAlarm.SUM
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; fitsSystemWindows = true
            setPadding(dp(20), dp(if (sum) 20 else 72), dp(20), dp(28)); setBackgroundColor(DARK)
        }
        clock = label("", if (sum) 52f else 76f, true)
        root.addView(clock)
        root.addView(label(r.label.ifBlank { "Alarm" }, if (sum) 24f else 32f, true).apply { maxLines = 3 })
        if (sum) keypad() else root.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))
        root.addView(
            HoldButton(this, if (sum) 10_000 else 3_000, if (sum) "Or hold for 10 seconds" else "Hold for 3 seconds to stop") { stop() },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(if (sum) 72 else 150)).apply { topMargin = dp(14) },
        )
        setContentView(root)
        var lit = false
        h.post(object : Runnable {
            override fun run() {
                clock.text = Alarms.time(System.currentTimeMillis())
                if (r.flash) { lit = !lit; root.setBackgroundColor(if (lit) AMBER else DARK) }
                h.postDelayed(this, 500) // one flash a second
            }
        })
    }

    private fun keypad() {
        if (a == 0) { a = Random.nextInt(12, 60); b = Random.nextInt(12, 40) }
        question = label("", 38f, true).also { root.addView(it) }
        show()
        for (row in listOf("123", "456", "789", "<0=")) {
            val line = LinearLayout(this)
            for (c in row) line.addView(
                label(when (c) { '<' -> "Delete"; '=' -> "Done"; else -> c.toString() }, if (c.isDigit()) 30f else 20f, true).apply {
                    setBackgroundColor(KEY); isClickable = true; isFocusable = true
                    setOnClickListener { press(c) }
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) },
            )
            root.addView(line, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        }
    }

    private fun show() { question?.text = "$a + $b = ${typed.ifBlank { "?" }}" }

    private fun press(c: Char) {
        when (c) {
            '<' -> typed = typed.dropLast(1)
            '=' -> if (typed.toIntOrNull() == a + b) { stop(); return } else typed = ""
            else -> if (typed.length < 3) typed += c
        }
        show()
    }

    private fun stop() {
        AlarmRinger.stop(this, "the alarm screen")
        finishAndRemoveTask()
    }

    /** Volume and back do nothing here, so a sleepy press can't quiet it. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean = when (event.keyCode) {
        KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE, KeyEvent.KEYCODE_BACK -> true
        else -> super.dispatchKeyEvent(event)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = Unit

    private companion object {
        const val DARK = 0xFF10241A.toInt()
        const val AMBER = 0xFFB3661B.toInt()
        const val KEY = 0xAA000000.toInt()
    }
}

/** Fills up while held; letting go starts over. Screen readers can press it with a normal double tap. */
private class HoldButton(context: android.content.Context, private val ms: Long, private val words: String, private val done: () -> Unit) : View(context) {
    private var since = 0L
    private var fired = false
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; typeface = Typeface.DEFAULT_BOLD }

    init {
        contentDescription = "Stop the alarm"
        isClickable = true
        isFocusable = true
        // Only reached by accessibility services and keyboards: touches are handled below.
        setOnClickListener { fire() }
    }

    private fun fire() { if (!fired) { fired = true; done() } }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> since = SystemClock.uptimeMillis()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> since = 0
        }
        invalidate()
        return true
    }

    override fun onDraw(canvas: Canvas) {
        val part = if (since == 0L) 0f else ((SystemClock.uptimeMillis() - since).toFloat() / ms).coerceAtMost(1f)
        val round = height / 5f
        fill.color = Color.WHITE
        canvas.drawRoundRect(RectF(0f, 0f, width.toFloat(), height.toFloat()), round, round, fill)
        fill.color = ArgbEvaluator().evaluate(part, 0xFFF2A65A.toInt(), 0xFF2E9E5B.toInt()) as Int
        if (part > 0) canvas.drawRoundRect(RectF(0f, 0f, width * part, height.toFloat()), round, round, fill)
        ink.color = 0xFF10241A.toInt()
        ink.textSize = 22 * resources.displayMetrics.density
        while (ink.measureText(words) > width * 0.92f && ink.textSize > 10) ink.textSize -= 2
        canvas.drawText(words, width / 2f, height / 2f - (ink.ascent() + ink.descent()) / 2, ink)
        if (part >= 1f) post { fire() } else if (since != 0L) postInvalidateOnAnimation()
    }
}
