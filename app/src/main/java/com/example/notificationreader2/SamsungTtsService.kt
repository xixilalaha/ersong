package com.example.notificationreader2

import android.media.AudioFormat
import android.speech.tts.*
import android.util.Log
import com.samsung.SMT.engine.SmtTTS
import java.util.Locale

/** Separate process isolates native synthesis from notification collection and playback control. */
class SamsungTtsService : TextToSpeechService() {
    private val lock = Any()
    @Volatile private var stopped = false
    @Volatile private var engine: SmtTTS? = null
    private var loadedVoice: String? = null
    override fun onGetLanguage() = arrayOf("zho", "CHN", "l02")
    override fun onIsLanguageAvailable(lang: String, country: String, variant: String): Int {
        if (lang !in listOf("zh", "zho") || country !in listOf("", "CN", "CHN")) return TextToSpeech.LANG_NOT_SUPPORTED
        return if (variant.isEmpty()) TextToSpeech.LANG_COUNTRY_AVAILABLE
        else if (variant == "l02" || variant == "g02") TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE else TextToSpeech.LANG_NOT_SUPPORTED
    }
    override fun onLoadLanguage(lang: String, country: String, variant: String) = onIsLanguageAvailable(lang, country, variant)
    override fun onGetVoices() = listOf("l02", "g02").map {
        Voice("zho-CHN-$it", Locale.SIMPLIFIED_CHINESE, Voice.QUALITY_HIGH, Voice.LATENCY_NORMAL, false, emptySet())
    }
    override fun onGetDefaultVoiceNameFor(lang: String, country: String, variant: String): String? =
        if (onIsLanguageAvailable(lang, country, variant) < 0) null else "zho-CHN-${if (variant == "g02") "g02" else "l02"}"
    override fun onIsValidVoiceName(name: String) = if (name == "zho-CHN-l02" || name == "zho-CHN-g02") TextToSpeech.SUCCESS else TextToSpeech.ERROR
    override fun onLoadVoice(name: String) = onIsValidVoiceName(name)
    override fun onStop() { stopped = true; engine?.stop() }
    override fun onSynthesizeText(request: SynthesisRequest, callback: SynthesisCallback) {
        stopped = false
        synchronized(lock) {
            try {
                val name = request.voiceName?.takeIf { it.isNotEmpty() } ?: "zho-CHN-l02"
                if (onIsLanguageAvailable(request.language, request.country, request.variant) < 0 || onIsValidVoiceName(name) != 0) {
                    callback.error(TextToSpeech.ERROR_INVALID_REQUEST); return
                }
                val voice = name.removePrefix("zho-CHN-")
                if (engine == null || loadedVoice != voice) {
                    engine?.close(); engine = null
                    engine = SamsungVoiceAssets.open(this, voice); loadedVoice = voice
                }
                val native = engine ?: return
                if (stopped || callback.start(native.sampleRate(), AudioFormat.ENCODING_PCM_16BIT, 1) != TextToSpeech.SUCCESS) return
                var bytes = 0L
                val result = native.synthesizeStreaming(request.charSequenceText.toString(),
                    request.speechRate.coerceIn(50, 200), request.pitch.coerceIn(50, 150)) { data ->
                    var offset = 0
                    while (offset < data.size && !stopped) {
                        val size = minOf(callback.maxBufferSize, data.size - offset)
                        if (callback.audioAvailable(data, offset, size) != TextToSpeech.SUCCESS) { stopped = true; break }
                        offset += size; bytes += size
                    }
                }
                if (!stopped) { if (result == 0 && bytes > 0) callback.done() else callback.error(TextToSpeech.ERROR_SYNTHESIS) }
                Log.i("EarSongSamsungTTS", "voice=$voice rate=${request.speechRate} pitch=${request.pitch} result=$result bytes=$bytes stopped=$stopped")
            } catch (error: Throwable) {
                Log.e("EarSongSamsungTTS", "Synthesis failed", error)
                if (!stopped) callback.error(TextToSpeech.ERROR_SYNTHESIS)
            }
            Unit
        }
    }
    override fun onDestroy() { onStop(); synchronized(lock) { engine?.close(); engine = null }; super.onDestroy() }
}
