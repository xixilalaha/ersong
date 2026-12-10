package com.example.notificationreader2

internal data class SpeechItem(
    val collapseKey: String?,
    val text: String,
    val sourcePackage: String?,
    val replacePending: Boolean = false,
    val attempts: Int = 0,
    val previewOwner: String? = null,
    val options: SpeechOptions? = null,
)

/** Owns both FIFO order and playback identity; late callbacks cannot complete a newer item. */
internal class SpeechQueue(private val capacity: Int = 256) {
    data class Active(val token: Long, val item: SpeechItem)
    private val pending = ArrayDeque<SpeechItem>()
    private var nextToken = 0L
    var active: Active? = null
        private set
    val size: Int get() = pending.size
    fun isEmpty() = pending.isEmpty()
    fun isNotEmpty() = pending.isNotEmpty()
    fun peekPending(): SpeechItem? = pending.firstOrNull()

    /** Returns rejected NEW items. Existing pending details are never evicted by an update. */
    fun enqueue(items: List<SpeechItem>): Int {
        val replaceKeys = items.filter { it.replacePending }.mapNotNull { it.collapseKey }.toSet()
        pending.removeAll { it.replacePending && it.collapseKey in replaceKeys }
        var rejected = 0
        for (item in items) {
            if (pending.size < capacity) pending.addLast(item) else rejected++
        }
        return rejected
    }

    fun begin(): Active? {
        if (active != null || pending.isEmpty()) return null
        return Active(++nextToken, pending.removeFirst()).also { active = it }
    }

    fun isCurrent(token: Long) = active?.token == token

    fun finish(token: Long): SpeechItem? {
        val current = active?.takeIf { it.token == token } ?: return null
        active = null
        return current.item
    }

    fun retry(token: Long): Boolean {
        val item = finish(token) ?: return false
        if (item.attempts >= 1) return false
        // Reserve the current item's place even when new arrivals have filled the pending queue.
        pending.addFirst(item.copy(attempts = item.attempts + 1))
        return true
    }

    fun interrupt(requeue: Boolean) {
        val item = active?.item
        active = null
        if (requeue && item != null) pending.addFirst(item)
    }

    /** Discard only pending items; an active utterance and its completion token remain valid. */
    fun discardPending(predicate: (SpeechItem) -> Boolean): Int {
        val before = pending.size
        pending.removeAll(predicate)
        return before - pending.size
    }

    fun clearPending() = pending.clear()
    fun clear() { pending.clear(); active = null }
}

internal object SpeechChunks {
    // Short chunks also give each watchdog a realistic, bounded playback duration.
    fun split(text: String, limit: Int = 240): List<String> {
        require(limit >= 2)
        val result = mutableListOf<String>()
        var offset = 0
        while (offset < text.length) {
            var end = minOf(offset + limit, text.length)
            if (end < text.length) {
                if (text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) end--
                val punctuation = (end - 1 downTo offset + (end - offset) / 2)
                    .firstOrNull { text[it] in "。！？!?；;，,\n " }
                if (punctuation != null) end = punctuation + 1
            }
            val chunk = text.substring(offset, end).trim()
            if (chunk.isNotEmpty()) result.add(chunk)
            offset = end
        }
        return result
    }

    fun timeoutMs(text: String, rate: Float = 1f): Long =
        maxOf(30_000L, (text.length * 500L / SpeechOptions(rate = rate).normalized().rate).toLong() + 10_000L)
}
