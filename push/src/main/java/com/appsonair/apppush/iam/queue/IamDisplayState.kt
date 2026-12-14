package com.appsonair.apppush.iam.queue

import android.util.AtomicFile
import com.appsonair.apppush.AppPushService
import com.appsonair.apppush.LogLevel
import com.appsonair.apppush.iam.model.IamRedisplay
import com.appsonair.apppush.iam.model.IamRedisplayMode
import org.json.JSONObject
import java.io.File

/**
 * Display counters per install (§8.4, §8.5): how often and when each message became visible,
 * and when any did (for `MIN_TIME_SINCE`). `state.json` next to the other IAM files; not changed
 * by login, logout or a new subscription. Counted only when a message was actually visible.
 * Main thread.
 */
internal class IamDisplayState(dir: File?) {

    /** [lastPublishedMs]: last time the message was seen in a messages file (or shown); drives pruning. */
    data class Entry(val count: Int, val lastShownMs: Long, val clicked: Boolean = false, val lastPublishedMs: Long = lastShownMs)

    private val file: AtomicFile? = dir?.let { AtomicFile(File(it, "state.json")) }
    private val entries = HashMap<String, Entry>()

    /** Wall-clock time the last message (any) became visible; null = never on this install. */
    var lastShownAnyMs: Long? = null
        private set

    init { load() }

    operator fun get(messageId: String): Entry? = entries[messageId]

    fun recordShown(messageId: String, nowMs: Long) {
        val previous = entries[messageId]
        entries[messageId] = Entry((previous?.count ?: 0) + 1, nowMs, previous?.clicked ?: false, nowMs)
        lastShownAnyMs = nowMs
        save()
    }

    /** Records a click; true when it is the first one on this install (`is_first`). */
    fun markClicked(messageId: String): Boolean {
        val entry = entries[messageId] ?: return false
        if (entry.clicked) return false
        entries[messageId] = entry.copy(clicked = true)
        save()
        return true
    }

    /** Whether redisplay allows another display now (§4.4). */
    fun allows(messageId: String, redisplay: IamRedisplay, nowMs: Long): Boolean {
        val entry = entries[messageId] ?: return true
        val gapPassed = nowMs - entry.lastShownMs >= redisplay.delaySeconds * 1000
        return when (redisplay.mode) {
            IamRedisplayMode.ONCE -> false
            IamRedisplayMode.EVERY_TIME -> gapPassed
            IamRedisplayMode.LIMITED -> entry.count < redisplay.limit && gapPassed
        }
    }

    /**
     * A messages file was loaded with [publishedIds]. Counters of messages missing from it are kept
     * (a paused message or a suspended plan comes back with its counters: M8, M13, M23); only
     * entries absent from every file for [PRUNE_AFTER_MS] are forgotten, so the file stays small.
     */
    fun notePublished(publishedIds: Set<String>, nowMs: Long) {
        var changed = false
        for (id in publishedIds) {
            val entry = entries[id] ?: continue
            // Refresh at most daily, so a new file doesn't always mean a disk write.
            if (nowMs - entry.lastPublishedMs > PUBLISHED_REFRESH_MS) {
                entries[id] = entry.copy(lastPublishedMs = nowMs)
                changed = true
            }
        }
        if (entries.values.removeAll { nowMs - it.lastPublishedMs > PRUNE_AFTER_MS }) changed = true
        if (changed) save()
    }

    private fun load() {
        val f = file ?: return
        if (!f.baseFile.exists()) return
        runCatching {
            val json = JSONObject(String(f.readFully(), Charsets.UTF_8))
            lastShownAnyMs = json.optLong("last_shown_any_ms").takeIf { it > 0 }
            val messages = json.optJSONObject("messages") ?: JSONObject()
            for (id in messages.keys()) {
                val e = messages.optJSONObject(id) ?: continue
                val lastShown = e.optLong("last_shown_ms")
                entries[id] = Entry(e.optInt("count"), lastShown, e.optBoolean("clicked"), e.optLong("last_published_ms", lastShown))
            }
        }.onFailure { AppPushService.log("IAM: display counters unreadable — starting fresh.", LogLevel.WARN, it) }
    }

    private fun save() {
        val f = file ?: return
        val messages = JSONObject()
        entries.forEach { (id, e) -> messages.put(id, JSONObject().put("count", e.count).put("last_shown_ms", e.lastShownMs).put("clicked", e.clicked).put("last_published_ms", e.lastPublishedMs)) }
        val json = JSONObject().put("v", 1).put("messages", messages)
        lastShownAnyMs?.let { json.put("last_shown_any_ms", it) }
        var out: java.io.FileOutputStream? = null
        try {
            f.baseFile.parentFile?.mkdirs()
            out = f.startWrite()
            out.write(json.toString().toByteArray(Charsets.UTF_8))
            f.finishWrite(out)
        } catch (t: Throwable) {
            out?.let { f.failWrite(it) }
            AppPushService.log("IAM: could not save display counters.", LogLevel.WARN, t)
        }
    }

    companion object {
        const val PRUNE_AFTER_MS = 90L * 24 * 60 * 60 * 1000
        private const val PUBLISHED_REFRESH_MS = 24L * 60 * 60 * 1000
    }
}
