package com.example.notificationreader2

import android.content.Context
import android.media.AudioAttributes
import android.os.Handler
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import java.util.Locale

/** All state is confined to the main looper; engine callbacks are marshalled onto it. */
class TtsSpeaker(
    context: Context,
    private val engineOverride: String? = null,
    private val onReady: (Boolean) -> Unit = {}
) {
    private val tag = "NotifTTS"
    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ready = false
    private var closed = false
    private var engineGeneration = 0L
    private var playbackGeneration = 0L
    private var initAttempts = 0
    private var createdAtMs = 0L
    private var speakCountSinceInit = 0
    private var stableVoice: Voice? = null
    private var selectedEngine: String? = null
    private val completionToken = Any()
    private data class Completion(val text: String, val generation: Long, val callback: (Boolean) -> Unit)
    private val completions = mutableMapOf<String, Completion>()

    init { startInit() }

    fun isReady(): Boolean = ready

    fun shouldRefreshAfterSpeak(): Boolean = speakCountSinceInit >= MAX_SPEAKS_PER_SESSION ||
        SystemClock.elapsedRealtime() - createdAtMs >= MAX_SESSION_AGE_MS

    private fun startInit() {
        if (closed) return
        val generation = ++engineGeneration
        initAttempts++
        createdAtMs = SystemClock.elapsedRealtime()
        ready = false
        // Preserve explicit default-engine selection for Xiaomi/MIUI compatibility.
        selectedEngine = engineOverride?.takeIf { it.isNotBlank() } ?: SpeechSettingsPrefs.engine(appContext)
        Log.d(tag, "TTS init attempt=$initAttempts engine=$selectedEngine")
        val listener = TextToSpeech.OnInitListener { status ->
            // Also handles synchronous failure during the TextToSpeech constructor.
            handler.post {
                if (!closed && generation == engineGeneration) configureEngine(status, generation)
            }
        }
        try {
            tts = if (selectedEngine.isNullOrBlank()) TextToSpeech(appContext, listener)
                else TextToSpeech(appContext, listener, selectedEngine)
        } catch (e: RuntimeException) {
            Log.w(tag, "TTS constructor failed", e)
            initializationFailed(generation)
            return
        }
        handler.postDelayed({
            if (!ready && !closed && generation == engineGeneration) initializationFailed(generation)
        }, INIT_TIMEOUT_MS)
    }

    private fun configureEngine(status: Int, generation: Long) {
        if (ready) return
        val engine = tts
        if (status != TextToSpeech.SUCCESS || engine == null) {
            initializationFailed(generation)
            return
        }
        try {
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) = complete(utteranceId, true, generation)
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) = complete(utteranceId, false, generation)
                override fun onError(utteranceId: String?, errorCode: Int) = complete(utteranceId, false, generation)
                override fun onStop(utteranceId: String?, interrupted: Boolean) = complete(utteranceId, false, generation)
            })
            try {
                engine.setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            } catch (e: RuntimeException) {
                Log.w(tag, "set audio attributes failed", e)
            }
            val languageResult = engine.setLanguage(Locale.SIMPLIFIED_CHINESE)
            if (languageResult < TextToSpeech.LANG_AVAILABLE) {
                initializationFailed(generation)
                return
            }
            if (!applyVoiceParams(engine, SpeechSettingsPrefs.read(appContext))) {
                initializationFailed(generation)
                return
            }
            stableVoice = try { engine.voice } catch (e: RuntimeException) {
                Log.w(tag, "capture voice failed", e)
                null
            }
            ready = true
            onReady(true)
        } catch (e: RuntimeException) {
            Log.w(tag, "TTS configuration failed", e)
            initializationFailed(generation)
        }
    }

    private fun initializationFailed(generation: Long) {
        if (closed || generation != engineGeneration) return
        // Invalidate callbacks from the failed instance before shutting it down.
        ++engineGeneration
        ready = false
        val old = tts
        tts = null
        try { old?.shutdown() } catch (e: RuntimeException) { Log.w(tag, "TTS shutdown failed", e) }
        if (initAttempts < MAX_INIT_ATTEMPTS) {
            handler.postDelayed({ startInit() }, 500L)
        } else {
            Log.e(tag, "TTS initialization failed after $initAttempts attempts")
            onReady(false)
        }
    }

    fun speak(text: String, options: SpeechOptions = SpeechSettingsPrefs.read(appContext), onDone: (Boolean) -> Unit) {
        val engine = tts
        val safeText = text.withTerminalPauseMarker()
        if (!ready || engine == null || safeText.isBlank() || safeText.length > TextToSpeech.getMaxSpeechInputLength()) {
            onDone(false)
            return
        }
        val utteranceId = "notif_${System.nanoTime()}"
        completions[utteranceId] = Completion(text, playbackGeneration, onDone)
        Log.d(tag, "speak id=$utteranceId chars=${text.length}")
        val settings = options.normalized()
        if (selectedEngine != appContext.packageName) restoreStableVoice(engine)
        if (!applyVoiceParams(engine, settings)) {
            complete(utteranceId, false, engineGeneration)
            return
        }
        val parameters = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, settings.volume) }
        val result = try {
            engine.speak(safeText, TextToSpeech.QUEUE_ADD, parameters, utteranceId)
        } catch (e: RuntimeException) {
            Log.w(tag, "TTS speak failed", e)
            TextToSpeech.ERROR
        }
        if (result != TextToSpeech.SUCCESS) complete(utteranceId, false, engineGeneration)
        else speakCountSinceInit++
    }

    private fun complete(id: String?, success: Boolean, engineId: Long) {
        handler.post {
            if (closed || engineId != engineGeneration) return@post
            val completion = completions.remove(id) ?: return@post
            handler.postAtTime({
                if (!closed && completion.generation == playbackGeneration) completion.callback(success)
            }, completionToken, SystemClock.uptimeMillis() + if (success) completion.text.tailGuardDelayMs() else 0L)
        }
    }

    private fun applyVoiceParams(engine: TextToSpeech, options: SpeechOptions): Boolean {
        return try {
            if (selectedEngine == appContext.packageName) {
                val voice = engine.voices?.firstOrNull { it.name == options.voiceName } ?: return false
                if (engine.setVoice(voice) != TextToSpeech.SUCCESS) return false
            }
            val rateResult = engine.setSpeechRate(options.rate)
            val pitchResult = engine.setPitch(options.pitch)
            Log.d(tag, "speech settings voice=${options.voice} rate=${options.rate} pitch=${options.pitch} volume=${options.volume}")
            rateResult == TextToSpeech.SUCCESS && pitchResult == TextToSpeech.SUCCESS
        } catch (error: RuntimeException) {
            Log.w(tag, "apply voice settings failed", error)
            false
        }
    }

    private fun restoreStableVoice(engine: TextToSpeech) {
        val voice = stableVoice ?: return
        try {
            val current = engine.voice
            if (current?.name != voice.name) {
                Log.d(tag, "restore TTS voice from=${current?.name} to=${voice.name}")
            }
            val result = engine.setVoice(voice)
            if (result != TextToSpeech.SUCCESS) {
                Log.w(tag, "restore TTS voice returned result=$result voice=${voice.name}")
            }
        } catch (t: Throwable) {
            Log.w(tag, "restore TTS voice failed", t)
        }
    }

    private fun String.withTerminalPauseMarker(): String {
        val trimmed = trim()
        if (trimmed.isEmpty()) return trimmed
        val last = trimmed.last()
        val hasTerminalPunctuation = last in "。！？!?."
        if (hasTerminalPunctuation) return trimmed

        val withoutHangingPause = trimmed.trimEnd('，', ',', '、', '；', ';', '：', ':')
        return if (withoutHangingPause.isEmpty()) trimmed else "$withoutHangingPause。"
    }

    private fun String.tailGuardDelayMs(): Long {
        val trimmed = trim()
        val lastSegment = trimmed.substringAfterLast('：').trim()
        return when {
            lastSegment.length <= 1 -> 1200L
            trimmed.length <= 8 -> 900L
            else -> 500L
        }
    }

    fun stopNow() {
        ++playbackGeneration
        completions.clear()
        handler.removeCallbacksAndMessages(completionToken)
        try { tts?.stop() } catch (e: RuntimeException) { Log.w(tag, "TTS stop failed", e) }
    }

    fun shutdown() {
        if (closed) return
        closed = true
        ready = false
        ++engineGeneration
        ++playbackGeneration
        completions.clear()
        handler.removeCallbacksAndMessages(null)
        val engine = tts
        tts = null
        try { engine?.shutdown() } catch (e: RuntimeException) { Log.w(tag, "TTS shutdown failed", e) }
    }

    companion object {
        private const val MAX_INIT_ATTEMPTS = 3
        private const val INIT_TIMEOUT_MS = 5_000L
        private const val MAX_SPEAKS_PER_SESSION = 12
        private const val MAX_SESSION_AGE_MS = 10 * 60 * 1000L
    }
}
