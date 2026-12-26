package com.gabink.screentime

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

/**
 * Manages persisted locked-app packages, temporary parent-PIN bypasses,
 * and currently detected foreground application info.
 */
object AppLockManager {

    private const val PREFS_NAME = "screentime_applock_prefs"
    private const val KEY_LOCKED_PACKAGES = "locked_packages"
    private const val KEY_POLICY_VERSION = "policy_version"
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

    fun resolveAppLabel(context: Context, packageName: String): String {
        return try {
            val pm = context.packageManager
            val appInfo = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(appInfo)?.toString()?.takeIf { it.isNotBlank() } ?: packageName
        } catch (_: PackageManager.NameNotFoundException) {
            packageName
        }
    }

    fun isAccessibilityServiceEnabled(context: Context): Boolean {
        val enabledServices = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false

        val expected = ComponentName(context, AppLockAccessibilityService::class.java)
        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(enabledServices)
        while (splitter.hasNext()) {
            val component = ComponentName.unflattenFromString(splitter.next())
            if (component == expected) {
                return true
            }
        }
        return false
    }

    fun createAccessibilitySettingsIntent(): Intent {
        return Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
}
