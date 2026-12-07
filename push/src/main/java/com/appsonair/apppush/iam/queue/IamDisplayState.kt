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

    data class Entry(val count: Int, val lastShownMs: Long, val clicked: Boolean = false)

    private val file: AtomicFile? = dir?.let { AtomicFile(File(it, "state.json")) }
    private val entries = HashMap<String, Entry>()

    /** Wall-clock time the last message (any) became visible; null = never on this install. */
    var lastShownAnyMs: Long? = null
        private set

    init { load() }

    operator fun get(messageId: String): Entry? = entries[messageId]

    fun recordShown(messageId: String, nowMs: Long) {
        val previous = entries[messageId]
        entries[messageId] = Entry((previous?.count ?: 0) + 1, nowMs, previous?.clicked ?: false)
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

    /** Forgets messages that are no longer published, so the file does not grow forever. */
    fun retainOnly(publishedIds: Set<String>) {
        if (entries.keys.retainAll(publishedIds)) save()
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
                entries[id] = Entry(e.optInt("count"), e.optLong("last_shown_ms"), e.optBoolean("clicked"))
            }
        }.onFailure { AppPushService.log("IAM: display counters unreadable — starting fresh.", LogLevel.WARN, it) }
    }

    private fun save() {
        val f = file ?: return
        val messages = JSONObject()
        entries.forEach { (id, e) -> messages.put(id, JSONObject().put("count", e.count).put("last_shown_ms", e.lastShownMs).put("clicked", e.clicked)) }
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
}
