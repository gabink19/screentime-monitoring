package com.gabink.screentime

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Restarts [RemoteControlService] automatically after device reboot
 * when the child device has already been paired with the parent server.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED) {
            AppLockManager.loadFromPrefs(context)
            RemoteControlService.startIfPaired(context)
        }
    }
}
