package com.gabink.screentime

import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Pure PIN validation and salted SHA-256 hashing utilities.
 */
object PinHasher {
    const val PIN_LENGTH = 4

    fun isValidPin(pin: String): Boolean {
        return pin.length == PIN_LENGTH && pin.all { it.isDigit() }
    }

    fun generateSalt(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun hashPin(pin: String, salt: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val input = "$salt:$pin".toByteArray(Charsets.UTF_8)
        return digest.digest(input).joinToString("") { "%02x".format(it) }
    }

    fun verifyPin(pin: String, salt: String, expectedHash: String): Boolean {
        if (!isValidPin(pin) || salt.isEmpty() || expectedHash.isEmpty()) return false
        return hashPin(pin, salt) == expectedHash
    }
}
