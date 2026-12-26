package com.gabink.screentime

import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

/**
 * Manages persisted locked-app packages, temporary parent-PIN bypasses,
 * Usage Access / Overlay permission checks, and foreground app blocking.
 */
object AppLockManager {

    private const val PREFS_NAME = "screentime_applock_prefs"
    private const val KEY_LOCKED_PACKAGES = "locked_packages"
    private const val KEY_POLICY_VERSION = "policy_version"
    private const val LOCK_LAUNCH_DEBOUNCE_MS = 1_200L
    const val TEMP_UNLOCK_DURATION_MS = 10 * 60_000L

    private val tempUnlocks = ConcurrentHashMap<String, Long>()
    private val _lockedPackages = MutableStateFlow<Set<String>>(emptySet())
    val lockedPackages: StateFlow<Set<String>> = _lockedPackages.asStateFlow()

    @Volatile
    var currentForegroundPackage: String = ""
        private set

    @Volatile
    var currentForegroundLabel: String = ""
        private set

    @Volatile
    private var lastLockLaunchElapsedMs: Long = 0L

    @Volatile
    private var lastLaunchedPackage: String = ""

    fun loadFromPrefs(context: Context): Set<String> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getStringSet(KEY_LOCKED_PACKAGES, emptySet()).orEmpty().toSet()
        _lockedPackages.value = saved
        return saved
    }

    fun getPolicyVersion(context: Context): Int {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getInt(KEY_POLICY_VERSION, 0)
    }

    fun updatePolicy(context: Context, packages: Set<String>, policyVersion: Int) {
        val clean = packages.map { it.trim() }.filter { it.isNotEmpty() && it != context.packageName }.toSet()
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putStringSet(KEY_LOCKED_PACKAGES, clean)
            .putInt(KEY_POLICY_VERSION, policyVersion)
            .apply()
        _lockedPackages.value = clean

        // If parent explicitly re-locked a package via policy update, clear its temp unlock.
        val iterator = tempUnlocks.keys.iterator()
        while (iterator.hasNext()) {
            val pkg = iterator.next()
            if (pkg in clean) {
                iterator.remove()
            }
        }
    }

    fun clearPolicy(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .remove(KEY_LOCKED_PACKAGES)
            .putInt(KEY_POLICY_VERSION, 0)
            .apply()
        tempUnlocks.clear()
        _lockedPackages.value = emptySet()
    }

    fun updateForegroundApp(context: Context, packageName: String) {
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return
        currentForegroundPackage = pkg
        currentForegroundLabel = resolveAppLabel(context, pkg)
    }

    fun grantTemporaryUnlock(packageName: String, durationMs: Long = TEMP_UNLOCK_DURATION_MS) {
        val pkg = packageName.trim()
        if (pkg.isNotEmpty()) {
            tempUnlocks[pkg] = SystemClock.elapsedRealtime() + durationMs
        }
    }

    fun shouldBlockPackage(context: Context, packageName: String?): Boolean {
        val locked = _lockedPackages.value.ifEmpty { loadFromPrefs(context) }
        return AppLockPolicy.shouldBlockPackage(
            packageName = packageName,
            selfPackageName = context.packageName,
            lockedPackages = locked,
            tempUnlockExpiryByPackage = tempUnlocks,
            nowElapsedMs = SystemClock.elapsedRealtime()
        )
    }

    fun enforceLockIfNeeded(context: Context, activePackageOverride: String? = null) {
        val pkg = activePackageOverride?.trim().takeIf { !it.isNullOrEmpty() } ?: currentForegroundPackage
        if (pkg.isEmpty()) return
        if (!shouldBlockPackage(context, pkg)) return

        val now = SystemClock.elapsedRealtime()
        if (pkg == lastLaunchedPackage && (now - lastLockLaunchElapsedMs) < LOCK_LAUNCH_DEBOUNCE_MS) {
            return
        }
        lastLaunchedPackage = pkg
        lastLockLaunchElapsedMs = now
        launchLockScreen(context, pkg)
    }

    fun launchLockScreen(context: Context, lockedPackage: String) {
        val label = resolveAppLabel(context, lockedPackage)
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

    fun resolveAppLabel(context: Context, packageName: String): String {
        return try {
            val pm = context.packageManager
            val appInfo = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(appInfo).toString().takeIf { it.isNotBlank() } ?: packageName
        } catch (_: PackageManager.NameNotFoundException) {
            packageName
        }
    }

    fun hasUsageAccessPermission(context: Context): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
            ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    fun hasOverlayPermission(context: Context): Boolean {
        return Settings.canDrawOverlays(context)
    }

    fun isAppLockReady(context: Context): Boolean {
        return hasUsageAccessPermission(context) && hasOverlayPermission(context)
    }

    fun createUsageAccessSettingsIntent(context: Context): Intent {
        return Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun createOverlaySettingsIntent(context: Context): Intent {
        return Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${context.packageName}")
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
}
