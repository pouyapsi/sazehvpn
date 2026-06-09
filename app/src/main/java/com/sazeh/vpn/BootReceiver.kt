package com.sazeh.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val cfg = ConfigManager(context)
        if (cfg.activeProfile != null) {
            context.startService(
                Intent(context, SazehVpnService::class.java).apply {
                    action = SazehVpnService.ACTION_START
                    putExtra(SazehVpnService.EXTRA_PROFILE_ID, cfg.activeProfileId)
                }
            )
        }
    }
}
