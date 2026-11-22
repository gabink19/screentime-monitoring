package com.gabink.screentime

/**
 * Compares semantic version strings (e.g. "v1.0.2" vs "1.0.0").
 */
object AppVersionComparator {

    fun normalize(version: String): String {
        return version.trim().removePrefix("v").removePrefix("V")
    }

    fun isNewerVersion(remoteTag: String, currentVersion: String): Boolean {
        val remoteParts = parseParts(normalize(remoteTag))
        val currentParts = parseParts(normalize(currentVersion))
        val maxLen = maxOf(remoteParts.size, currentParts.size)

        for (i in 0 until maxLen) {
            val r = remoteParts.getOrElse(i) { 0 }
            val c = currentParts.getOrElse(i) { 0 }
            if (r > c) return true
            if (r < c) return false
        }
        return false
    }

    private fun parseParts(version: String): List<Int> {
        return version.split(".", "-", "+")
            .takeWhile { it.all { ch -> ch.isDigit() } && it.isNotEmpty() }
            .map { it.toInt() }
    }
}
