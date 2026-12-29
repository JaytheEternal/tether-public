package com.jaytheeternal.tether

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build

/** Opens Claude Duet (or the Claude app) from the widget and the Hey Claude notification. */
object ClaudeLauncher {
    fun intent(context: Context): Intent {
        val pkg = Prefs(context).claudePackage
        val launch = context.packageManager.getLaunchIntentForPackage(pkg)
            ?: Intent(Intent.ACTION_VIEW, Uri.parse("https://claude.ai/messages"))
        return launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    fun pending(context: Context): PendingIntent =
        PendingIntent.getActivity(context, 99, intent(context), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
}

/** After a restart: put back the live link, motion sensing and the stream schedule. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        Workers.schedule(context)
        Motion.register(context)
        Sound.scheduleNightly(context)
        TetherService.refresh(context)
    }
}
