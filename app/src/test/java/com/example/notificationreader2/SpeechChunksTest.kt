package com.example.notificationreader2

import org.junit.Assert.*
import org.junit.Test

class SpeechChunksTest {
    @Test fun longTextIsSplitWithoutLosingContent() {
        val text = "连续消息".repeat(1500)
        val chunks = SpeechChunks.split(text)
        assertTrue(chunks.all { it.length <= 240 })
        assertEquals(text, chunks.joinToString(""))
    }

    @Test fun doesNotSplitEmojiSurrogatePair() {
        val text = "a".repeat(239) + "😀" + "b".repeat(240)
        val chunks = SpeechChunks.split(text)
        assertEquals(text, chunks.joinToString(""))
        assertTrue(chunks.none { it.last().isHighSurrogate() || it.first().isLowSurrogate() })
    }

    @Test fun prefersSentenceBoundaryAndIgnoresBlankText() {
        val text = "甲".repeat(150) + "。" + "乙".repeat(150)
        assertEquals("甲".repeat(150) + "。", SpeechChunks.split(text).first())
        assertTrue(SpeechChunks.split("   ").isEmpty())
    }

    @Test fun watchdogAllowsLongerThanThirtySecondsForLongChunk() {
        assertEquals(30_000L, SpeechChunks.timeoutMs("你好"))
        assertEquals(130_000L, SpeechChunks.timeoutMs("甲".repeat(240)))
    }
}
