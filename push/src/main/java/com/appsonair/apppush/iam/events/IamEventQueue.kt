package com.appsonair.apppush.iam.events

import android.util.AtomicFile
import com.appsonair.apppush.AppPushService
import com.appsonair.apppush.LogLevel
import com.appsonair.apppush.services.PushApiService
import com.appsonair.apppush.services.PushSessionService
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executor

internal enum class IamEventType(val route: String) {
    IMPRESSION("impression"), CLICK("click"), PAGE_VIEW("page-view"), DISMISS("dismiss")
}

/**
 * One report for S2–S5 (§8.3). [extras] holds the route's own fields. [isFirst] stays on the
 * device (it is not in the backend's body). [displayId] is one UUID per showing, shared by all its
 * events: the backend drops an event whose message, display id, type and action or page it has
 * already seen, from any device. [sessionId] is the backend session the event happened
 * in; when none was known yet, the one current at send time is used.
 */
internal data class IamEvent(
    val type: IamEventType,
    val messageId: String,
    val displayId: String,
    val isFirst: Boolean,
    val language: String?,
    val timestampMs: Long,
    val extras: Map<String, Any> = emptyMap(),
    val sessionId: String? = null
) {
    fun toJson(): JSONObject = JSONObject()
        .put("type", type.name).put("message_id", messageId).put("display_id", displayId)
        .put("is_first", isFirst).put("language", language ?: JSONObject.NULL).put("timestamp", timestampMs)
        .put("session_id", sessionId ?: JSONObject.NULL)
        .put("extras", JSONObject(extras))

    /** The request body: `subscription_id, session_id, display_id, language, platform, occurred_at` plus [extras]. */
    fun body(subscriptionId: String, currentSessionId: String?): JSONObject = JSONObject()
        .put("subscription_id", subscriptionId)
        .apply { (sessionId ?: currentSessionId)?.let { put("session_id", it) } }
        .put("display_id", displayId)
        .apply { language?.let { put("language", it) } }
        .put("platform", PLATFORM)
        // Epoch ms, like the other SDK time fields (§8.1).
        .put("occurred_at", timestampMs)
        .apply { extras.forEach { (k, v) -> put(k, v) } }

    companion object {
        const val PLATFORM = "ANDROID"

        fun fromJson(json: JSONObject): IamEvent? = runCatching {
            val extras = json.optJSONObject("extras")?.let { e -> e.keys().asSequence().associateWith { e.get(it) } }.orEmpty()
            IamEvent(
                IamEventType.valueOf(json.getString("type")), json.getString("message_id"), json.getString("display_id"),
                json.getBoolean("is_first"), json.optString("language").takeIf { it.isNotEmpty() && it != "null" },
                json.getLong("timestamp"), extras,
                json.optString("session_id").takeIf { it.isNotEmpty() && it != "null" }
            )
        }.getOrNull()
    }
}

/**
 * In-app message events, sent one at a time from a file-backed queue (§8.10):
 *
 * - At most [MAX_EVENTS]; when full, the oldest page view goes first, then the oldest event.
 *   Events older than 7 days are dropped (the backend accepts them up to 7 days late, B11).
 * - `2xx` (including a duplicate), `400`, `404` and other final `4xx` remove the event.
 *   `429` waits for `Retry-After`; `5xx` and offline back off 2 s × 2ⁿ up to 5 min.
 * - No subscription id yet: held until one exists.
 *
 * State lives on [executor] (`aoa-iam`).
 */
internal class IamEventQueue(
    dir: File?,
    private val executor: Executor,
    private val subscriptionId: () -> String?,
    private val sessionId: () -> String? = { PushSessionService.backendSessionId },
    private val schedule: (delayMs: Long, task: Runnable) -> Unit,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val send: (path: String, body: JSONObject, (PushApiService.Result) -> Unit) -> Unit =
        { path, body, done -> PushApiService.post(path, body, done) }
) {
    private val file: AtomicFile? = dir?.let { AtomicFile(File(it, "events.json")) }
    private val events = ArrayList<IamEvent>()
    private var loaded = false
    private var inFlight = false
    private var failures = 0
    private var waitUntil = 0L

    fun enqueue(event: IamEvent) = executor.execute {
        load()
        events += event
        trim()
        save()
        drain()
    }

    /** Foreground, a new subscription id, connectivity: try again now. */
    fun flush() = executor.execute {
        load()
        waitUntil = 0
        drain()
    }

    /** For tests. */
    internal fun pending(): List<IamEvent> = events.toList()

    private fun drain() {
        if (inFlight || events.isEmpty()) return
        val now = clock()
        if (now < waitUntil) return
        val subscription = subscriptionId()
        if (subscription.isNullOrBlank()) {
            AppPushService.log("IAM: ${events.size} event(s) held — no subscription id yet.", LogLevel.DEBUG)
            return
        }
        val event = events.first()
        val path = "in-app-messages/${event.messageId}/${event.type.route}"
        inFlight = true
        AppPushService.log("IAM: POST /$path", LogLevel.DEBUG)
        send(path, event.body(subscription, sessionId())) { result -> executor.execute { onResult(event, result) } }
    }

    private fun onResult(event: IamEvent, result: PushApiService.Result) {
        inFlight = false
        when (result) {
            is PushApiService.Result.Success -> { failures = 0; remove(event) }
            is PushApiService.Result.Failure -> when {
                result.code == 429 -> backOff(result.retryAfterMs)
                result.retryable -> backOff(null)
                else -> {
                    AppPushService.log("IAM: ${event.type} for ${event.messageId} refused (${result.code}) — dropped.", LogLevel.WARN)
                    failures = 0
                    remove(event)
                }
            }
        }
    }

    private fun remove(event: IamEvent) {
        events.remove(event)
        save()
        drain()
    }

    private fun backOff(retryAfterMs: Long?) {
        val delay = retryAfterMs?.coerceIn(0, MAX_BACKOFF_MS)
            ?: (BASE_BACKOFF_MS shl minOf(failures, 20)).coerceAtMost(MAX_BACKOFF_MS)
        // The server named the wait: that is not a failure that should grow the next one.
        if (retryAfterMs == null) failures++
        waitUntil = clock() + delay
        AppPushService.log("IAM: events paused for ${delay}ms.", LogLevel.DEBUG)
        schedule(delay, Runnable { executor.execute { drain() } })
    }

    private fun trim() {
        val cutoff = clock() - MAX_AGE_MS
        events.removeAll { it.timestampMs < cutoff }
        while (events.size > MAX_EVENTS) {
            val pageView = events.indexOfFirst { it.type == IamEventType.PAGE_VIEW }
            events.removeAt(if (pageView >= 0) pageView else 0)
        }
    }

    private fun load() {
        if (loaded) return
        loaded = true
        val f = file ?: return
        if (!f.baseFile.exists()) return
        runCatching {
            val arr = JSONArray(String(f.readFully(), Charsets.UTF_8))
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let(IamEvent::fromJson)?.let { events += it }
            trim()
        }.onFailure { AppPushService.log("IAM: saved events unreadable — dropped.", LogLevel.WARN, it) }
    }

    private fun save() {
        val f = file ?: return
        val arr = JSONArray().apply { events.forEach { put(it.toJson()) } }
        var out: java.io.FileOutputStream? = null
        try {
            f.baseFile.parentFile?.mkdirs()
            out = f.startWrite()
            out.write(arr.toString().toByteArray(Charsets.UTF_8))
            f.finishWrite(out)
        } catch (t: Throwable) {
            out?.let { f.failWrite(it) }
            AppPushService.log("IAM: could not save events.", LogLevel.WARN, t)
        }
    }

    companion object {
        const val MAX_EVENTS = 500
        const val MAX_AGE_MS = 7 * 24 * 60 * 60 * 1000L
        const val BASE_BACKOFF_MS = 2_000L
        const val MAX_BACKOFF_MS = 5 * 60 * 1000L
    }
}
