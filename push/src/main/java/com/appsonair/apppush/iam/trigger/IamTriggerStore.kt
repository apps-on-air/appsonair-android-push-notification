package com.appsonair.apppush.iam.trigger

import com.appsonair.apppush.AppPushService
import com.appsonair.apppush.LogLevel
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The app's in-memory triggers (§4.4, §8.5): `addTrigger(s)`, `removeTrigger(s)`, `clearTriggers`.
 * Never saved: a new process starts with none. Each change bumps a sequence number per key, so
 * the engine can tell whether a key a message uses changed since that message last showed
 * ("re-triggered"). Thread-safe; listeners run on the caller's thread.
 */
internal class IamTriggerStore {

    fun interface Listener { fun onTriggersChanged(changedKeys: Set<String>) }

    private val values = HashMap<String, Any>()
    private val changedAt = HashMap<String, Long>()
    private var seq = 0L
    private val listeners = CopyOnWriteArrayList<Listener>()

    fun addListener(listener: Listener) { listeners.addIfAbsent(listener) }
    fun removeListener(listener: Listener) { listeners.remove(listener) }

    /** Current sequence number: pass it back to [changedSince] later. */
    @get:Synchronized val sequence: Long get() = seq

    @Synchronized fun snapshot(): Map<String, Any> = HashMap(values)

    fun add(key: String, value: Any) = addAll(mapOf(key to value))

    /** Values must be text (≤ 512 chars), numbers or booleans; bad entries are skipped with a WARN. */
    fun addAll(triggers: Map<String, Any?>) {
        val changed = mutableSetOf<String>()
        synchronized(this) {
            for ((key, raw) in triggers) {
                val value = normalize(key, raw) ?: continue
                if (values[key] == value) continue
                values[key] = value
                changedAt[key] = ++seq
                changed += key
            }
        }
        notify(changed)
    }

    fun remove(key: String) = removeAll(listOf(key))

    fun removeAll(keys: Collection<String>) {
        val changed = mutableSetOf<String>()
        synchronized(this) {
            for (key in keys) {
                if (values.remove(key) != null) {
                    changedAt[key] = ++seq
                    changed += key
                }
            }
        }
        notify(changed)
    }

    fun clear() = removeAll(synchronized(this) { values.keys.toList() })

    /** True when any of [keys] changed after [sequence] was read. */
    @Synchronized fun changedSince(keys: Set<String>, sequence: Long): Boolean =
        keys.any { (changedAt[it] ?: 0L) > sequence }

    private fun normalize(key: String, raw: Any?): Any? {
        if (key.isBlank() || key.length > MAX_KEY_CHARS) return reject(key, "key empty or longer than $MAX_KEY_CHARS")
        return when (raw) {
            is String -> raw.takeIf { it.length <= MAX_TEXT_CHARS } ?: reject(key, "text longer than $MAX_TEXT_CHARS")
            is Boolean -> raw
            is Number -> raw.toDouble().takeIf { it.isFinite() } ?: reject(key, "not a finite number")
            else -> reject(key, "value must be text, a number or a boolean")
        }
    }

    private fun reject(key: String, reason: String): Any? {
        AppPushService.log("IAM: trigger \"${key.take(64)}\" ignored — $reason.", LogLevel.WARN)
        return null
    }

    private fun notify(changed: Set<String>) {
        if (changed.isEmpty()) return
        for (listener in listeners) {
            try {
                listener.onTriggersChanged(changed)
            } catch (t: Throwable) {
                AppPushService.log("IAM: trigger listener threw — skipped.", LogLevel.ERROR, t)
            }
        }
    }

    companion object {
        const val MAX_KEY_CHARS = 128
        const val MAX_TEXT_CHARS = 512
    }
}
