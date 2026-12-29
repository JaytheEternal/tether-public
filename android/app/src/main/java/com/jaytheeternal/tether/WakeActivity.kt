package com.jaytheeternal.tether

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle

/**
 * A see-through screen that a "Hey Claude" wake opens first. It can show over the lock screen and turn the
 * screen on, so on a locked phone it brings up the unlock prompt (PIN, fingerprint or face). Once the phone
 * unlocks it opens Claude, and if the unlock is cancelled it just closes. Without it, Claude opened behind
 * the lock screen and all the user saw was the screen lighting up.
 */
class WakeActivity : Activity() {
    companion object {
        private const val TARGET = "target"
        private const val WHAT = "what"

        fun intent(context: Context, target: Intent, what: String): Intent =
            Intent(context, WakeActivity::class.java)
                .putExtra(TARGET, target)
                .putExtra(WHAT, what)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
    }

    private var handled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        if (savedInstanceState != null) { finish(); return }

        val target = targetIntent()
        val what = intent.getStringExtra(WHAT) ?: "Claude"
        if (target == null) { finish(); return }

        val keyguard = getSystemService(KeyguardManager::class.java)
        if (!keyguard.isKeyguardLocked) {
            open(target, what)
            return
        }
        keyguard.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
            override fun onDismissSucceeded() = open(target, what)

            override fun onDismissCancelled() = stop("unlock was cancelled, so $what didn't open")

            override fun onDismissError() = stop("couldn't bring up the unlock prompt, so $what didn't open")
        })
    }

    @Suppress("DEPRECATION")
    private fun targetIntent(): Intent? =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(TARGET, Intent::class.java)
        else intent.getParcelableExtra(TARGET)

    private fun open(target: Intent, what: String) {
        if (handled) return
        handled = true
        val prefs = Prefs(this)
        try {
            startActivity(target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            prefs.wakeResult = "opened $what"
        } catch (e: Exception) {
            prefs.wakeResult = "couldn't open $what: ${e.message ?: "unknown error"}"
        }
        SyncEngine.syncAsync(this)
        finish()
    }

    private fun stop(reason: String) {
        if (handled) return
        handled = true
        Prefs(this).wakeResult = reason
        SyncEngine.syncAsync(this)
        finish()
    }

    override fun finish() {
        super.finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}
