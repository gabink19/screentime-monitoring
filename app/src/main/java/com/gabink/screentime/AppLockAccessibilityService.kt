package com.gabink.screentime

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.view.accessibility.AccessibilityEvent

/**
 * Monitors foreground window switches so apps locked remotely by parents
 * are blocked immediately with [AppLockActivity].
 */
class AppLockAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        AppLockManager.loadFromPrefs(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return

        val packageName = event.packageName?.toString()?.trim().orEmpty()
        if (packageName.isEmpty()) return

        // Ignore our own lock/dashboard screens when tracking foreground child apps.
        if (packageName != this.packageName && packageName != "com.android.systemui") {
            AppLockManager.updateForegroundApp(this, packageName)
        }

        if (AppLockManager.shouldBlockPackage(this, packageName)) {
            launchLockScreen(this, packageName)
        }
    }

    override fun onInterrupt() = Unit

    companion object {
        fun enforceLockIfNeeded(context: Context) {
            val currentPkg = AppLockManager.currentForegroundPackage
            if (currentPkg.isNotEmpty() && AppLockManager.shouldBlockPackage(context, currentPkg)) {
                launchLockScreen(context, currentPkg)
            }
        }

        fun launchLockScreen(context: Context, lockedPackage: String) {
            val label = AppLockManager.resolveAppLabel(context, lockedPackage)
            val intent = Intent(context.applicationContext, AppLockActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                addFlags(Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
                putExtra(AppLockActivity.EXTRA_LOCKED_PACKAGE, lockedPackage)
                putExtra(AppLockActivity.EXTRA_LOCKED_LABEL, label)
            }
            context.applicationContext.startActivity(intent)
        }
    }
}
