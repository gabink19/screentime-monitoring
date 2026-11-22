package com.gabink.screentime

/**
 * Formats warm, gentle Indonesian TTS narrator messages for children,
 * addressing the child by name whenever provided.
 */
object NarrationMessages {

    private fun cleanName(rawName: String?): String? {
        return rawName?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun onStart(rawName: String?, minutes: Int): String {
        val name = cleanName(rawName)
        return if (name != null) {
            "Halo $name, waktu bermainnya dimulai ya, selama $minutes menit. Selamat bermain!"
        } else {
            "Halo, waktu bermainnya dimulai ya, selama $minutes menit. Selamat bermain!"
        }
    }

    fun onFiveMinutesLeft(rawName: String?): String {
        val name = cleanName(rawName)
        return if (name != null) {
            "Halo $name, waktu bermainnya tinggal 5 menit lagi ya."
        } else {
            "Halo, waktu bermainnya tinggal 5 menit lagi ya."
        }
    }

    fun onOneMinuteLeft(rawName: String?): String {
        val name = cleanName(rawName)
        return if (name != null) {
            "$name, yuk siap-siap selesai ya, waktu bermainnya tinggal 1 menit lagi."
        } else {
            "Yuk siap-siap selesai ya, waktu bermainnya tinggal 1 menit lagi."
        }
    }

    fun onTimeUp(rawName: String?): String {
        val name = cleanName(rawName)
        return if (name != null) {
            "$name, waktu kamu sudah habis ya. Yuk istirahat dulu."
        } else {
            "Waktu kamu sudah habis ya. Yuk istirahat dulu."
        }
    }
}
