package com.gabink.screentime

/**
 * Pure policy helpers for remote server URL normalization and app-lock decisions.
 * Kept Android-free so every rule is covered by JVM unit tests.
 */
object AppLockPolicy {

    private val ALWAYS_ALLOWED_PACKAGES = setOf(
        "com.android.systemui",
        "android"
    )

    fun normalizeServerUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        return if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            trimmed
        } else {
            "http://$trimmed"
        }
    }

    fun shouldBlockPackage(
        packageName: String?,
        selfPackageName: String,
        lockedPackages: Set<String>,
        tempUnlockExpiryByPackage: Map<String, Long>,
        nowElapsedMs: Long
    ): Boolean {
        val pkg = packageName?.trim().orEmpty()
        if (pkg.isEmpty()) return false
        if (pkg == selfPackageName) return false
        if (pkg in ALWAYS_ALLOWED_PACKAGES) return false
        if (pkg !in lockedPackages) return false

        val unlockUntil = tempUnlockExpiryByPackage[pkg]
        if (unlockUntil != null && nowElapsedMs < unlockUntil) {
            return false
        }
        return true
    }
}
