package com.gabink.screentime

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import java.io.File
import java.security.MessageDigest

/**
 * Verifies that a downloaded APK has the exact same package name and
 * signing certificate SHA-256 fingerprint as the currently installed app.
 */
object ApkSignatureVerifier {

    data class VerificationResult(
        val isValid: Boolean,
        val reason: String
    )

    fun verifyDownloadedApk(context: Context, apkFile: File): VerificationResult {
        if (!apkFile.exists() || apkFile.length() == 0L) {
            return VerificationResult(false, "File APK tidak ditemukan atau kosong.")
        }

        val installedCerts = getInstalledAppCertSha256(context)
        if (installedCerts.isEmpty()) {
            return VerificationResult(false, "Gagal membaca signature aplikasi terpasang.")
        }

        val pm = context.packageManager
        val flags = signatureFlags()
        @Suppress("DEPRECATION")
        val archiveInfo: PackageInfo? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(
                apkFile.absolutePath,
                PackageManager.PackageInfoFlags.of(flags.toLong())
            )
        } else {
            pm.getPackageArchiveInfo(apkFile.absolutePath, flags)
        }

        if (archiveInfo == null) {
            return VerificationResult(false, "File APK tidak valid atau rusak.")
        }

        if (archiveInfo.packageName != context.packageName) {
            return VerificationResult(
                false,
                "Package APK (${archiveInfo.packageName}) tidak sesuai dengan aplikasi ini."
            )
        }

        val apkCerts = extractCertSha256(archiveInfo)
        if (apkCerts.isEmpty()) {
            return VerificationResult(false, "APK update tidak memiliki signature.")
        }

        val matches = apkCerts.any { it in installedCerts }
        return if (matches) {
            VerificationResult(true, "Signature APK valid.")
        } else {
            VerificationResult(
                false,
                "Signature APK tidak cocok dengan signature aplikasi terpasang."
            )
        }
    }

    private fun getInstalledAppCertSha256(context: Context): Set<String> {
        val pm = context.packageManager
        val flags = signatureFlags()
        @Suppress("DEPRECATION")
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(flags.toLong())
            )
        } else {
            pm.getPackageInfo(context.packageName, flags)
        }
        return extractCertSha256(info)
    }

    @Suppress("DEPRECATION")
    private fun signatureFlags(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
    }

    @Suppress("DEPRECATION")
    private fun extractCertSha256(info: PackageInfo): Set<String> {
        val signatures: Array<Signature> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = info.signingInfo ?: return emptySet()
            if (signingInfo.hasMultipleSigners()) {
                signingInfo.apkContentsSigners
            } else {
                signingInfo.signingCertificateHistory
            }
        } else {
            info.signatures ?: emptyArray()
        }

        return signatures.map { sha256Hex(it.toByteArray()) }.toSet()
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }
}
