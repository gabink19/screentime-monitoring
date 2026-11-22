package com.gabink.screentime

/**
 * Formats Indonesian TTS narrator messages, addressing the user by name
 * whenever a name is provided.
 */
object NarrationMessages {

    private fun cleanName(rawName: String?): String? {
        return rawName?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun onStart(rawName: String?, minutes: Int): String {
        val name = cleanName(rawName)
        return if (name != null) {
            "Timer dimulai. Waktu bermain $name $minutes menit."
        } else {
            "Timer dimulai. Waktu bermain kamu $minutes menit."
        }
    }

    fun onFiveMinutesLeft(rawName: String?): String {
        val name = cleanName(rawName)
        return if (name != null) {
            "Perhatian $name, waktu bermain akan berakhir 5 menit lagi."
        } else {
            "Perhatian, waktu bermain akan berakhir 5 menit lagi."
        }
    }

    fun onOneMinuteLeft(rawName: String?): String {
        val name = cleanName(rawName)
        return if (name != null) {
            "Perhatian $name, waktu bermain akan berakhir 1 menit lagi."
        } else {
            "Perhatian, waktu bermain akan berakhir 1 menit lagi."
        }
    }

    fun onTimeUp(rawName: String?): String {
        val name = cleanName(rawName)
        return if (name != null) {
            "$name, waktu kamu sudah habis."
        } else {
            "Waktu kamu sudah habis."
        }
    }
}
