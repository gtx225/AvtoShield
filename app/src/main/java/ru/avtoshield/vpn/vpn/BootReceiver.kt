package ru.avtoshield.vpn.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import ru.avtoshield.vpn.AvtoShieldApp

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // An update ends the application together with the VPN: the one that was on comes back.
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            if (AvtoShieldVpnService.wasOn(context)) { Guard.arm(context); Guard.revive(context) }
            return
        }
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val app = context.applicationContext as? AvtoShieldApp ?: return
        if (!app.brain.settings.value.autoStartOnBoot) return
        if (VpnService.prepare(context) != null) return
        context.startForegroundService(
            Intent(context, AvtoShieldVpnService::class.java).setAction(AvtoShieldVpnService.ACTION_START)
        )
    }
}
