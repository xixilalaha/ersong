package com.example.notificationreader2

import org.junit.Assert.*
import org.junit.Test

class SpeechQueueTest {
    private fun item(text: String, summary: Boolean = false) = SpeechItem("chat", text, "chat.app", summary)
    private fun pendingTexts(queue: SpeechQueue): List<String> = buildList {
        while (true) {
            val active = queue.begin() ?: break
            add(active.item.text)
            queue.finish(active.token)
        }
    }

    @Test fun remindersCollapseButDoNotRemoveQueuedDetails() {
        val queue = SpeechQueue()
        queue.enqueue(listOf(item("detail"), item("old reminder", true)))
        queue.enqueue(listOf(item("new reminder", true)))
        assertEquals(listOf("detail", "new reminder"), pendingTexts(queue))
    }

    @Test fun lateCompletionAfterTimeoutCannotFinishNextPlayback() {
        val queue = SpeechQueue()
        queue.enqueue(listOf(item("A"), item("B")))
        val a = queue.begin()!!
        assertTrue(queue.retry(a.token))
        val retryA = queue.begin()!!
        assertNull(queue.finish(a.token))
        assertTrue(queue.isCurrent(retryA.token))
        assertFalse(queue.retry(retryA.token))
        val b = queue.begin()!!
        assertNull(queue.finish(a.token))
        assertNull(queue.finish(retryA.token))
        assertTrue(queue.isCurrent(b.token))
        assertEquals("B", b.item.text)
    }

    @Test fun stopInvalidatesPendingSubmitAndLateDoneTokens() {
        val queue = SpeechQueue()
        queue.enqueue(listOf(item("A"), item("B")))
        val a = queue.begin()!!
        queue.clear()
        assertFalse(queue.isCurrent(a.token))
        assertNull(queue.begin())
        queue.enqueue(listOf(item("C")))
        val c = queue.begin()!!
        assertNull(queue.finish(a.token))
        assertTrue(queue.isCurrent(c.token))
    }

    @Test fun engineReloadRetainsInterruptedItemBeforePendingItems() {
        val queue = SpeechQueue()
        queue.enqueue(listOf(item("A"), item("B")))
        val a = queue.begin()!!
        queue.interrupt(requeue = true)
        assertFalse(queue.isCurrent(a.token))
        assertEquals(listOf("A", "B"), pendingTexts(queue))
    }

    @Test fun unlockClearsOnlyPendingItems() {
        val queue = SpeechQueue()
        queue.enqueue(listOf(item("A"), item("B")))
        val a = queue.begin()!!
        queue.clearPending()
        assertTrue(queue.isCurrent(a.token))
        assertEquals("A", queue.finish(a.token)?.text)
        assertNull(queue.begin())
    }

    @Test fun fullQueueReportsRejectedNewItemsAndRetainsAcceptedItems() {
        val queue = SpeechQueue(capacity = 2)
        assertEquals(0, queue.enqueue(listOf(item("A"), item("B"))))
        assertEquals(1, queue.enqueue(listOf(item("C"))))
        assertEquals(listOf("A", "B"), pendingTexts(queue))
    }

    @Test fun retryRetainsReservedActiveSlotWhenPendingQueueIsFull() {
        val queue = SpeechQueue(capacity = 2)
        queue.enqueue(listOf(item("A"), item("B")))
        val a = queue.begin()!!
        queue.enqueue(listOf(item("C")))
        assertTrue(queue.retry(a.token))
        assertEquals(listOf("A", "B", "C"), pendingTexts(queue))
    }

    @Test fun beginDoesNotSubmitTwoItemsConcurrently() {
        val queue = SpeechQueue()
        queue.enqueue(listOf(item("A"), item("B")))
        queue.begin()
        assertNull(queue.begin())
    }
}
