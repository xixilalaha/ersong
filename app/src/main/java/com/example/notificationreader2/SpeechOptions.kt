package com.example.notificationreader2

import kotlin.math.round

data class SpeechOptions(
    val voice: String = "l02",
    val rate: Float = 1f,
    val pitch: Float = 1f,
    val volume: Float = 1f,
) {
    fun normalized() = copy(
        voice = if (voice == "g02") "g02" else "l02",
        rate = normalize(rate, 0.5f, 2f),
        pitch = normalize(pitch, 0.5f, 1.5f),
        volume = normalize(volume, 0f, 1f),
    )
    val voiceName: String get() = "zho-CHN-$voice"
    val voiceLabel: String get() = if (voice == "g02") "B" else "A"

    private fun normalize(value: Float, min: Float, max: Float): Float =
        round((if (value.isFinite()) value else 1f).coerceIn(min, max) * 20f) / 20f
}
