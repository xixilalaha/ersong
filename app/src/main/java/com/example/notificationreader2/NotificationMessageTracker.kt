package com.example.notificationreader2

/** A notification is a snapshot, not necessarily a single new chat message. */
internal data class NotificationMessage(
    val text: String,
    val sender: String = "",
    val timestamp: Long? = null,
    val senderId: String = sender
)

/** Main-thread confined. No notification content is persisted. */
internal class NotificationMessageTracker(
    private val ttlMs: Long = 10 * 60 * 1000L,
    private val maxNotifications: Int = 256
) {
    private data class Identity(val text: String, val sender: String, val timestamp: Long?, val occurrence: Int)
    private data class State(
        val seen: LinkedHashSet<Identity> = linkedSetOf(),
        var previous: List<Identity> = emptyList(),
        var touchedAt: Long = 0L
    )
    private val states = LinkedHashMap<String, State>(16, 0.75f, true)

    private fun identities(messages: List<NotificationMessage>): List<Identity> {
        val counts = mutableMapOf<Triple<String, String, Long?>, Int>()
        return messages.map { message ->
            val key = Triple(message.text, message.senderId, message.timestamp)
            val occurrence = counts.getOrDefault(key, 0) + 1
            counts[key] = occurrence
            Identity(message.text, message.senderId, message.timestamp, occurrence)
        }
    }

    fun newMessages(key: String, messages: List<NotificationMessage>, nowMs: Long): List<NotificationMessage> {
        states.entries.removeAll { nowMs - it.value.touchedAt > ttlMs }
        val state = states[key] ?: return messages
        return messages.zip(identities(messages)).filter { (_, id) ->
            // Without message timestamps only snapshot overlap is observable. Preserve occurrence counts.
            if (id.timestamp == null) id !in state.previous else id !in state.seen
        }.map { it.first }
    }

    /** Call only once delivery to the foreground service has succeeded (or there is no delta). */
    fun remember(key: String, messages: List<NotificationMessage>, nowMs: Long) {
        val ids = identities(messages)
        val state = states.getOrPut(key) { State() }
        state.previous = ids
        state.touchedAt = nowMs
        for (id in ids.filter { it.timestamp != null }) {
            state.seen.remove(id)
            state.seen.add(id)
        }
        while (state.seen.size > 512) state.seen.remove(state.seen.first())
        while (states.size > maxNotifications) states.remove(states.keys.first())
    }
}
