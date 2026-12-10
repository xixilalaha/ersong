package com.example.notificationreader2

import org.junit.Assert.*
import org.junit.Test

class SpeechOptionsTest {
    @Test fun invalidImportedValuesCannotReachTheNativeEngine() {
        val settings = SpeechOptions("unknown", Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY).normalized()
        assertEquals(SpeechOptions(), settings)
        assertEquals(SpeechOptions("g02", 0.5f, 1.5f, 0f), SpeechOptions("g02", -4f, 9f, -1f).normalized())
    }
    @Test fun settingsRoundToSliderStepsAndKeepVoiceIdentity() {
        val settings = SpeechOptions("g02", 1.231f, 0.91f, 0.724f).normalized()
        assertEquals(SpeechOptions("g02", 1.25f, 0.9f, 0.7f), settings)
        assertEquals("zho-CHN-g02", settings.voiceName)
        assertEquals(settings, settings.normalized())
    }
    @Test fun slowSpeechHasEnoughTimeBeforeTheWatchdog() {
        assertEquals(130_000L, SpeechChunks.timeoutMs("字".repeat(240)))
        assertEquals(250_000L, SpeechChunks.timeoutMs("字".repeat(240), 0.5f))
    }
    @Test fun closingPreviewKeepsRealNotificationOrderAndActiveIdentity() {
        val queue = SpeechQueue()
        queue.enqueue(listOf(SpeechItem(null, "notification one", "app"),
            SpeechItem(null, "sample", null, previewOwner = "settings"),
            SpeechItem(null, "notification two", "app")))
        val first = queue.begin()!!
        assertEquals(1, queue.discardPending { it.previewOwner == "settings" })
        assertTrue(queue.isCurrent(first.token))
        queue.finish(first.token)
        assertEquals("notification two", queue.begin()!!.item.text)
    }
    @Test fun previewKeepsTheSettingsAtTheTimeItWasRequested() {
        val queue = SpeechQueue()
        val selected = SpeechOptions("g02", 1.25f, 0.9f, 0.7f)
        queue.enqueue(listOf(SpeechItem(null, "sample", null, previewOwner = "settings", options = selected)))
        assertEquals(selected, queue.begin()!!.item.options)
    }
}
