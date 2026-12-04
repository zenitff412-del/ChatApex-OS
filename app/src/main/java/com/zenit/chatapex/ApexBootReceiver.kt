package com.zenit.chatapex

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

class ApexBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            val prefs = context.getSharedPreferences(ApexBackgroundService.PREFS_NAME, Context.MODE_PRIVATE)
            if (prefs.getBoolean(ApexBackgroundService.KEY_BG_ENABLED, false)) {
                val svcIntent = Intent(context, ApexBackgroundService::class.java).apply {
                    this.action = ApexBackgroundService.ACTION_START
                }
                try {
                    ContextCompat.startForegroundService(context, svcIntent)
                } catch (_: Exception) {
                    // Android 14+ may restrict certain FGS starts on boot without exemption
                }
            }
        }
    }
}
