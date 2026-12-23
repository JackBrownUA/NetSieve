package io.github.jackbrownua.netsieve.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

class VpnActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val serviceIntent = Intent(context, NetSieveVpnService::class.java).apply {
            this.action = action
        }
        when (action) {
            NetSieveVpnService.ACTION_STOP,
            NetSieveVpnService.ACTION_PAUSE -> {
                runCatching { context.startService(serviceIntent) }
            }
            NetSieveVpnService.ACTION_RESUME -> {
                runCatching { ContextCompat.startForegroundService(context, serviceIntent) }
            }
        }
    }
}
