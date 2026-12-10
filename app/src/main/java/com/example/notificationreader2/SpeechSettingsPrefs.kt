package com.example.notificationreader2

import android.content.Context

object SpeechSettingsPrefs {
    private fun prefs(context: Context) = context.getSharedPreferences("prefs", Context.MODE_PRIVATE)
    fun read(context: Context): SpeechOptions = with(prefs(context)) {
        SpeechOptions(getString("speech_voice", "l02") ?: "l02", getFloat("speech_rate", 1f),
            getFloat("speech_pitch", 1f), getFloat("speech_volume", 1f)).normalized()
    }
    fun save(context: Context, options: SpeechOptions) = with(options.normalized()) {
        prefs(context).edit().putString("speech_voice", voice).putFloat("speech_rate", rate)
            .putFloat("speech_pitch", pitch).putFloat("speech_volume", volume).apply()
    }
    /** Upgrade the old test-plugin selection; preserve other explicitly selected engines. */
    fun engine(context: Context): String {
        val stored = prefs(context).getString("tts_engine", null)
        return if (stored.isNullOrBlank() || stored == "com.example.samsungttsprobe") {
            context.packageName.also { setEngine(context, it) }
        } else stored
    }
    fun setEngine(context: Context, engine: String) {
        prefs(context).edit().putString("tts_engine", engine).apply()
    }
}
