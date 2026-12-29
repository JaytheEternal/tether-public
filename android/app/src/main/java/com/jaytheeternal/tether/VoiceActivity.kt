package com.jaytheeternal.tether

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import kotlin.concurrent.thread

/**
 * "Learn my voice": records 20 short "Hey Claude" clips and 45 seconds of ordinary talk, then trains the
 * personal check (see [Voice]). Recordings stay in Tether's private files on this phone.
 */
class VoiceActivity : Activity() {
    private companion object {
        const val BG = 0xFF10241A.toInt()
        const val CARD = 0xFF1D3B2A.toInt()
        const val AMBER = 0xFFF2A65A.toInt()
        const val ON_AMBER = 0xFF1D3B2A.toInt()
        const val TEXT = 0xFFF3F1EA.toInt()
        const val MUTED = 0xFFB8C4BB.toInt()

        /** What to do for each clip, so the recordings cover how the owner really says it. */
        fun hint(i: Int) = when (i) {
            in 0..7 -> "Hold the phone as usual and say it normally."
            in 8..10 -> "Say it quietly, the way you would in a quiet room at night."
            in 11..14 -> "Put the phone down and say it from across the room."
            in 15..17 -> "Say it with music, the TV or other noise on, if you can."
            else -> "Say it quickly, the way you would when you're in a hurry."
        }
    }

    private lateinit var title: TextView
    private lateinit var body: TextView
    private lateinit var status: TextView
    private lateinit var meter: ProgressBar
    private lateinit var main: Button
    private lateinit var second: Button
    @Volatile private var busy = false
    @Volatile private var stopTalk = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        actionBar?.hide()
        window.statusBarColor = BG
        window.navigationBarColor = BG
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(24), dp(20), dp(32)) }
        col.addView(text("Learn my voice", 24f, true))
        col.addView(text("Tether learns how you say \"Hey Claude\", so it can listen more closely and ignore other voices. Your recordings stay on this phone, in Tether's own files.", 14f, color = MUTED))
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply { setColor(CARD); cornerRadius = dp(24).toFloat() }
            setPadding(dp(18), dp(16), dp(18), dp(18))
        }
        title = text("", 18f, true); body = text("", 15f); status = text("", 13f, color = MUTED)
        meter = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100; progress = 0 }
        card.addView(title); card.addView(body); card.addView(meter); card.addView(status)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(12), 0, 0) }
        main = pill("", true) {}; second = pill("", false) {}
        row.addView(main, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(44)))
        row.addView(second, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(44)).apply { marginStart = dp(8) })
        card.addView(row)
        col.addView(card, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16) })
        val del = pill("Delete my recordings", false) {
            if (busy) return@pill
            Voice.deleteAll(this); Prefs(this).voiceCheck = false; TetherService.refresh(this); show()
            status.text = "Deleted your recordings and your voice check."
        }
        col.addView(del, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(44)).apply { topMargin = dp(16) })
        val scroll = ScrollView(this).apply { addView(col); setBackgroundColor(BG) }
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            }
            insets
        }
        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        // Hey Claude lets go of the mic while this screen is open.
        Voice.recorderOpen = true
        TetherService.refresh(this)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
        }
        show()
    }

    override fun onPause() {
        stopTalk = true
        Voice.recorderOpen = false
        TetherService.startFromApp(this)
        super.onPause()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) = show()

    /** Shows the next step: the next clip, the talk recording, or learning. */
    private fun show() {
        if (busy) return
        meter.progress = 0
        val done = Voice.clipsDone(this)
        val next = (0 until Voice.CLIPS).firstOrNull { Voice.clip(this, it).length() == 0L }
        when {
            next != null -> {
                title.text = "\"Hey Claude\", clip ${next + 1} of ${Voice.CLIPS}"
                body.text = "${hint(next)} Tap Record, then say \"Hey Claude\" once. It records for 3 seconds."
                set(main, "Record") { recordClip(next) }
                if (done > 0) set(second, "Redo the last one") { Voice.clip(this, lastClip()).delete(); show() } else hide(second)
            }
            Voice.talk(this).length() == 0L -> {
                title.text = "Now just talk"
                body.text = "Talk normally for 45 seconds without saying \"Hey Claude\": read something out, or chat with someone. Music or the TV in the background helps. This teaches Tether what isn't a wake."
                set(main, "Record 45 seconds") { recordTalk() }
                set(second, "Redo the last clip") { Voice.clip(this, lastClip()).delete(); show() }
            }
            else -> {
                title.text = if (Voice.hasCheck(this)) "Your voice check is ready" else "Ready to learn"
                body.text = if (Voice.hasCheck(this)) "Hey Claude now uses it. You can record again or learn again at any time."
                else "Tether learns from your ${Voice.clipsDone(this)} clips and your talk. It takes about a minute."
                set(main, if (Voice.hasCheck(this)) "Learn again" else "Learn my voice") { learn() }
                set(second, "Record again") { Voice.deleteAll(this); show() }
            }
        }
    }

    private fun lastClip() = (0 until Voice.CLIPS).last { Voice.clip(this, it).length() > 0 }

    private fun recordClip(i: Int) = work("Recording… say \"Hey Claude\" now.") {
        val pcm = Voice.record(Voice.CLIP_MS) { level -> runOnUiThread { meter.progress = (level * 100).toInt() } }
        Voice.save(Voice.clip(this, i), pcm)
        val score = runCatching { Voice.bestScore(this, pcm) }.getOrDefault(0f)
        if (score >= Prefs(this).wakeThreshold) "Got it. Hey Claude heard that one." else "Got it. Hey Claude alone would have missed that one, which is what this fixes."
    }

    private fun recordTalk() {
        stopTalk = false
        set(second, "Stop early") { stopTalk = true }
        work("Recording… just talk.", keepSecond = true) {
            val start = System.currentTimeMillis()
            val pcm = Voice.record(Voice.TALK_MS, { stopTalk }) {
                val left = (Voice.TALK_MS - (System.currentTimeMillis() - start)) / 1000
                runOnUiThread { meter.progress = (100 - left * 100 / (Voice.TALK_MS / 1000)).toInt(); status.text = "Recording… ${left}s left" }
            }
            if (pcm.size < 16_000 * 15) "That was under 15 seconds. Record it again for a bit longer."
            else { Voice.save(Voice.talk(this), pcm); "Got it." }
        }
    }

    private fun learn() = work("Learning your voice…") {
        val r = Voice.train(this) { msg -> runOnUiThread { status.text = msg } }
        Prefs(this).voiceCheck = true
        val pct = Math.round(r.talkRejected * 100)
        "Done. Tested on clips it hadn't seen, it accepted ${r.heldOutAccepted} of ${r.heldOutClips} of your \"Hey Claude\"s and turned away $pct% of your other talk. Hey Claude now listens more closely and uses this check."
    }

    /** Runs [job] off the main thread with the buttons off, then shows its message and the next step. */
    private fun work(start: String, keepSecond: Boolean = false, job: () -> String) {
        if (busy) return
        busy = true
        status.text = start
        main.isEnabled = false
        if (!keepSecond) second.isEnabled = false
        thread {
            val msg = try { job() } catch (e: Exception) { "That didn't work: ${e.message ?: e.javaClass.simpleName}" }
            runOnUiThread {
                busy = false
                main.isEnabled = true; second.isEnabled = true
                show()
                status.text = msg
            }
        }
    }

    // ---------- small building blocks, in Tether's colors ----------

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()

    private fun text(s: String, size: Float, bold: Boolean = false, color: Int = TEXT) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setPadding(0, dp(4), 0, dp(4))
        setLineSpacing(0f, 1.15f)
    }

    private fun pill(label: String, filled: Boolean, onClick: () -> Unit) = Button(this).apply {
        text = label; isAllCaps = false; textSize = 14f
        setTextColor(if (filled) ON_AMBER else AMBER)
        background = if (filled) GradientDrawable().apply { setColor(AMBER); cornerRadius = dp(22).toFloat() }
        else GradientDrawable().apply { setStroke(dp(1), AMBER); cornerRadius = dp(22).toFloat() }
        stateListAnimator = null
        setPadding(dp(18), 0, dp(18), 0)
        setOnClickListener { onClick() }
    }

    private fun set(b: Button, label: String, onClick: () -> Unit) {
        b.text = label; b.visibility = android.view.View.VISIBLE; b.isEnabled = true
        b.setOnClickListener { onClick() }
    }

    private fun hide(b: Button) { b.visibility = android.view.View.GONE }
}
