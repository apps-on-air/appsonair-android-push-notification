package com.appsonair.apppush.iam.queue

import com.appsonair.apppush.iam.model.IamMessage

/**
 * Messages waiting to show, one at a time (§8.5). Deduped by message id; ordered previews first,
 * then `priority` (lowest first: 0, 1, 2, …; missing = 0), then the time they were queued,
 * then id. Main thread.
 */
internal class IamDisplayQueue {

    class Entry(
        val message: IamMessage,
        val enqueuedAt: Long,
        /** Failed renders so far: the second failure skips it for the Session. */
        val failures: Int = 0
    )

    private val entries = LinkedHashMap<String, Entry>()

    val size: Int get() = entries.size
    fun isEmpty() = entries.isEmpty()
    fun isNotEmpty() = entries.isNotEmpty()
    operator fun contains(messageId: String) = messageId in entries

    /** False when already queued (the earlier place is kept). A preview replaces its old entry. */
    fun offer(message: IamMessage, nowMs: Long, failures: Int = 0): Boolean {
        val existing = entries[message.id]
        if (existing != null && !(message.isPreview && !existing.message.isPreview)) return false
        entries[message.id] = Entry(message, existing?.enqueuedAt ?: nowMs, failures)
        return true
    }

    /** Puts an entry back as it was (no Activity to show on yet). */
    fun putBack(entry: Entry) { entries.putIfAbsent(entry.message.id, entry) }

    fun peek(): Entry? = entries.values.minWithOrNull(ORDER)

    fun poll(): Entry? = peek()?.also { entries.remove(it.message.id) }

    fun remove(messageId: String) = entries.remove(messageId)

    /** Drops every entry [keep] says no to; returns how many went. */
    fun retain(keep: (Entry) -> Boolean): Int {
        val before = entries.size
        entries.values.removeAll { !keep(it) }
        return before - entries.size
    }

    fun clear() = entries.clear()

    fun ids(): List<String> = entries.values.sortedWith(ORDER).map { it.message.id }

    private companion object {
        val ORDER: Comparator<Entry> = compareByDescending<Entry> { it.message.isPreview }
            .thenBy { it.message.delivery.priority }
            .thenBy { it.enqueuedAt }
            .thenBy { it.message.id }
    }
}
