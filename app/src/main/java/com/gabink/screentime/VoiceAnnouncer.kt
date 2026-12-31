package com.gabink.screentime

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Speaks Indonesian countdown announcements using Android TextToSpeech,
 * ducking background game/video audio and falling back cleanly if TTS is unavailable.
 */
class VoiceAnnouncer(context: Context) : TextToSpeech.OnInitListener {

    private data class PendingSpeech(
        val text: String,
        val onComplete: (() -> Unit)?
    )

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val completionCallbacks = ConcurrentHashMap<String, () -> Unit>()
    private val pendingQueue = ArrayDeque<PendingSpeech>()

    private var tts: TextToSpeech? = TextToSpeech(appContext, this)
    private var mediaPlayer: MediaPlayer? = null
    private val fetchExecutor = Executors.newSingleThreadExecutor()
    private var isReady = false
    private var isFailed = false
    private var activeFocusRequest: AudioFocusRequest? = null

    private val speechAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ALARM)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val engine = tts ?: return
            val idLocale = Locale("id", "ID")
            val result = engine.setLanguage(idLocale)
            if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
                engine.language = Locale.getDefault()
            }
            engine.setAudioAttributes(speechAttributes)
            engine.setSpeechRate(0.95f)
            engine.setPitch(1.03f)
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit

                override fun onDone(utteranceId: String?) {
                    finishUtterance(utteranceId)
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    finishUtterance(utteranceId)
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    finishUtterance(utteranceId)
                }
            })
            isReady = true
            flushPending()
        } else {
            isFailed = true
            flushPendingAsFallback()
        }
    }

    /**
     * Plays a cached GetRun Gemini TTS MP3 clip if available; otherwise falls back immediately
     * to Android TextToSpeech while prefetching the clip in the background for next time.
     */
    fun speakNarration(
        kind: String,
        minutes: Int,
        fallbackText: String,
        onComplete: (() -> Unit)? = null
    ) {
        val cachedFile = NarrationCache.getCachedClip(appContext, kind, minutes)
        if (cachedFile != null) {
            mainHandler.post { playAudioFile(cachedFile, fallbackText, onComplete) }
            return
        }
        if (RemoteConfigManager.isNarratorReady(appContext)) {
            fetchExecutor.execute {
                NarrationCache.fetchAndCacheClip(appContext, kind, minutes)
            }
        }
        speak(fallbackText, onComplete)
    }

    private fun playAudioFile(file: File, fallbackText: String, onComplete: (() -> Unit)?) {
        stopMediaPlayer()
        requestTransientFocus()
        playChime()

        val utteranceId = UUID.randomUUID().toString()
        if (onComplete != null) {
            completionCallbacks[utteranceId] = onComplete
            mainHandler.postDelayed({ finishUtterance(utteranceId) }, MEDIA_FALLBACK_TIMEOUT_MS)
        }

        try {
            val mp = MediaPlayer().apply {
                setAudioAttributes(speechAttributes)
                setVolume(WARNING_VOLUME, WARNING_VOLUME)
                setDataSource(file.absolutePath)
                setOnCompletionListener {
                    stopMediaPlayer()
                    finishUtterance(utteranceId)
                }
                setOnErrorListener { _, _, _ ->
                    stopMediaPlayer()
                    val pendingCallback = completionCallbacks.remove(utteranceId)
                    speak(fallbackText, pendingCallback)
                    true
                }
                prepare()
                start()
            }
            mediaPlayer = mp
        } catch (_: Exception) {
            stopMediaPlayer()
            val pendingCallback = completionCallbacks.remove(utteranceId)
            speak(fallbackText, pendingCallback)
        }
    }

    private fun stopMediaPlayer() {
        mediaPlayer?.let { mp ->
            try {
                if (mp.isPlaying) mp.stop()
            } catch (_: IllegalStateException) {
                // Ignore if already stopped.
            }
            try {
                mp.release()
            } catch (_: Exception) {
                // Ignore release errors.
            }
        }
        mediaPlayer = null
    }

    fun speak(text: String, onComplete: (() -> Unit)? = null) {
        mainHandler.post {
            if (isFailed) {
                playChime()
                onComplete?.invoke()
                return@post
            }
            if (!isReady) {
                pendingQueue.addLast(PendingSpeech(text, onComplete))
                return@post
            }
            speakInternal(text, onComplete)
        }
    }

    private fun flushPending() {
        while (pendingQueue.isNotEmpty()) {
            val item = pendingQueue.removeFirst()
            speakInternal(item.text, item.onComplete)
        }
    }

    private fun flushPendingAsFallback() {
        while (pendingQueue.isNotEmpty()) {
            val item = pendingQueue.removeFirst()
            playChime()
            item.onComplete?.invoke()
        }
    }

    private fun speakInternal(text: String, onComplete: (() -> Unit)?) {
        val engine = tts
        if (engine == null) {
            onComplete?.invoke()
            return
        }

        requestTransientFocus()
        playChime()

        val utteranceId = UUID.randomUUID().toString()
        if (onComplete != null) {
            completionCallbacks[utteranceId] = onComplete
            // Guarantee callback fires even if the TTS engine hangs or is silent.
            mainHandler.postDelayed({ finishUtterance(utteranceId) }, FALLBACK_TIMEOUT_MS)
        }

        val params = Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, WARNING_VOLUME)
        }
        val status = engine.speak(text, TextToSpeech.QUEUE_ADD, params, utteranceId)
        if (status == TextToSpeech.ERROR) {
            finishUtterance(utteranceId)
        }
    }

    private fun finishUtterance(utteranceId: String?) {
        if (utteranceId == null) return
        val callback = completionCallbacks.remove(utteranceId)
        if (completionCallbacks.isEmpty()) {
            abandonFocus()
        }
        if (callback != null) {
            mainHandler.post { callback.invoke() }
        }
    }

    private fun requestTransientFocus() {
        if (activeFocusRequest != null) return
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(speechAttributes)
            .build()
        audioManager.requestAudioFocus(request)
        activeFocusRequest = request
    }

    private fun abandonFocus() {
        activeFocusRequest?.let {
            audioManager.abandonAudioFocusRequest(it)
            activeFocusRequest = null
        }
    }

    private fun playChime() {
        try {
            val tone = ToneGenerator(AudioManager.STREAM_ALARM, WARNING_CHIME_VOLUME)
            tone.startTone(ToneGenerator.TONE_PROP_BEEP, 180)
            mainHandler.postDelayed({ tone.release() }, 250L)
        } catch (_: RuntimeException) {
            // Ignore on devices without audio sink
        }
    }

    fun release() {
        mainHandler.removeCallbacksAndMessages(null)
        completionCallbacks.clear()
        pendingQueue.clear()
        stopMediaPlayer()
        fetchExecutor.shutdownNow()
        abandonFocus()
        tts?.stop()
        tts?.shutdown()
        tts = null
    }

    companion object {
        private const val FALLBACK_TIMEOUT_MS = 6000L
        private const val MEDIA_FALLBACK_TIMEOUT_MS = 12000L

        // Owner's decision (2026-12-31): Kecilkan volume suara peringatan (MP3, TTS, dan chime) ke 50%.
        internal const val WARNING_VOLUME = 0.5f
        internal const val WARNING_CHIME_VOLUME = 40
    }
}
