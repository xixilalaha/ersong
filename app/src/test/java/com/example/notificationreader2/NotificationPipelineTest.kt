package com.example.notificationreader2

import org.junit.Assert.*
import org.junit.Test

class NotificationPipelineTest {
    private val tracker = NotificationMessageTracker()
    private val queue = SpeechQueue()
    private var clock = 0L

    private fun deliver(messages: List<NotificationMessage>, key: String = "chat") {
        val delta = tracker.newMessages(key, messages, ++clock)
        queue.enqueue(delta.map { SpeechItem(key, it.text, "chat.app") })
        tracker.remember(key, messages, clock)
    }

    private fun drain(): List<String> = buildList {
        while (true) {
            val active = queue.begin() ?: break
            add(active.item.text)
            queue.finish(active.token)
        }
    }

    @Test fun updateWhileSpeakingPreservesMiddleMessage() {
        val a = NotificationMessage("A", timestamp = 1)
        val b = NotificationMessage("B", timestamp = 2)
        val c = NotificationMessage("C", timestamp = 3)
        deliver(listOf(a, b))
        val speakingA = queue.begin()!!
        deliver(listOf(a, b, c))
        queue.finish(speakingA.token)
        assertEquals(listOf("B", "C"), drain())
    }

    @Test fun repeatedWordsWithDifferentMessageTimesAreBothRead() {
        val first = NotificationMessage("好的", "小明", 100)
        val second = NotificationMessage("好的", "小明", 101)
        deliver(listOf(first))
        assertEquals(listOf("好的"), drain())
        deliver(listOf(first, second))
        assertEquals(listOf("好的"), drain())
        deliver(listOf(first, second))
        assertEquals(emptyList<String>(), drain())
    }

    @Test fun differentSendersAtSameTimeAreDistinct() {
        deliver(listOf(NotificationMessage("好的", "甲", 100)))
        deliver(listOf(NotificationMessage("好的", "甲", 100), NotificationMessage("好的", "乙", 100)))
        assertEquals(listOf("好的", "好的"), drain())
    }

    @Test fun senderNameChangeDoesNotReplayMessageWithStableSenderId() {
        deliver(listOf(NotificationMessage("你好", "旧名字", 100, "person-1")))
        deliver(listOf(NotificationMessage("你好", "新名字", 100, "person-1")))
        assertEquals(listOf("你好"), drain())
    }

    @Test fun duplicateOccurrencesWithinSnapshotAreNotDistinctByTextOnly() {
        val message = NotificationMessage("好的", "甲", 100)
        deliver(listOf(message))
        deliver(listOf(message, message))
        deliver(listOf(message, message))
        assertEquals(listOf("好的", "好的"), drain())
    }

    @Test fun rollingInboxSnapshotOnlyAddsNewLines() {
        fun line(text: String) = NotificationMessage(text)
        deliver(listOf(line("A"), line("B")))
        deliver(listOf(line("B"), line("C")))
        deliver(listOf(line("B"), line("C")))
        assertEquals(listOf("A", "B", "C"), drain())
    }

    @Test fun repeatedInboxLinesUseOccurrenceCounts() {
        deliver(listOf(NotificationMessage("好的")))
        deliver(listOf(NotificationMessage("好的"), NotificationMessage("好的")))
        assertEquals(listOf("好的", "好的"), drain())
    }

    @Test fun separateConversationsDoNotDeduplicateEachOther() {
        deliver(listOf(NotificationMessage("好的", timestamp = 100)), "chat-a")
        deliver(listOf(NotificationMessage("好的", timestamp = 100)), "chat-b")
        assertEquals(listOf("好的", "好的"), drain())
    }

    @Test fun burstLargerThanOldEightItemLimitRetainsEveryItemInOrder() {
        val messages = (1..40).map { NotificationMessage("消息$it", timestamp = it.toLong()) }
        for (i in messages.indices) deliver(messages.take(i + 1))
        assertEquals(messages.map { it.text }, drain())
    }

    @Test fun failedDeliveryCanBeRetriedBecauseSnapshotIsNotCommitted() {
        val messages = listOf(NotificationMessage("A", timestamp = 100))
        assertEquals(messages, tracker.newMessages("chat", messages, 1))
        assertEquals(messages, tracker.newMessages("chat", messages, 2))
        tracker.remember("chat", messages, 2)
        assertEquals(emptyList<NotificationMessage>(), tracker.newMessages("chat", messages, 3))
    }

    @Test fun historyReturningAfterTemporaryOmissionDoesNotReplayTimestampedMessages() {
        val a = NotificationMessage("A", timestamp = 1)
        val b = NotificationMessage("B", timestamp = 2)
        deliver(listOf(a, b)); deliver(listOf(b)); deliver(listOf(a, b))
        assertEquals(listOf("A", "B"), drain())
    }
}
