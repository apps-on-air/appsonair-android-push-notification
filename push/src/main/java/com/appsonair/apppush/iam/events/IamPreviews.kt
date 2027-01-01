package com.appsonair.apppush.iam.events

import com.appsonair.apppush.AppPushService
import com.appsonair.apppush.LogLevel
import com.appsonair.apppush.iam.model.IamMessage
import com.appsonair.apppush.iam.model.IamMessageParser
import com.appsonair.apppush.services.PushApiService
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

/**
 * Test previews (§8.11, P10): the console's "Send test" pushes `aoa_iam_preview_id`; the SDK takes
 * that push before any host listener, fetches the message (S6) and shows it at once, ignoring
 * triggers, frequency, audience and `paused`, with no events. In the background it is held for
 * 10 minutes and shown on the next foreground.
 *
 * Fallback for a dropped push (B7, N2): on a test device, a foreground (at most every 2 minutes)
 * asks the backend for the subscription's pending previews and fetches the ones not seen yet. Each preview id is
 * handled once, whichever way it arrives first.
 */
internal class IamPreviews(
    private val show: (IamMessage) -> Unit,
    private val isForeground: () -> Boolean,
    private val runOnMain: (Runnable) -> Unit,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val get: (path: String, (PushApiService.Result) -> Unit) -> Unit = { path, done -> PushApiService.get(path, done) },
    private val subscriptionId: () -> String? = { null },
    private val isTestDevice: () -> Boolean = { false }
) {
    private var held: Pair<IamMessage, Long>? = null

    /** Preview ids already fetched (push or fallback), oldest first. */
    private val handled = LinkedHashSet<String>()

    /** Previews are numbered as they are asked for: one that downloads late never replaces a newer one. */
    private val lastRequest = AtomicInteger()
    private var newestReceived = 0 // main thread
    @Volatile private var pendingCheckInFlight = false
    @Volatile private var lastPendingCheckMs = 0L

    /** From the FCM service, any thread. True = the push was a preview and is consumed. */
    fun handlePush(data: Map<String, String>): Boolean {
        val previewId = previewIdIn(data) ?: return false
        if (!PREVIEW_ID.matches(previewId)) {
            AppPushService.log("IAM: preview push with a malformed id ignored.", LogLevel.WARN)
            return true
        }
        AppPushService.log("IAM: test preview $previewId received — fetching.", LogLevel.INFO)
        fetch(previewId)
        return true
    }

    /**
     * N2 fallback: on a test device, ask for this subscription's pending previews
     * (`{ previews: [{ preview_id, expires_at }] }`) and fetch the ones not handled yet.
     * Any thread; at most one check at a time.
     */
    fun checkPending() {
        if (!isTestDevice()) return
        val subscription = subscriptionId()?.takeIf { it.isNotBlank() } ?: return
        if (pendingCheckInFlight) return
        val now = clock()
        if (lastPendingCheckMs != 0L && now - lastPendingCheckMs < PENDING_CHECK_INTERVAL_MS) return
        lastPendingCheckMs = now
        pendingCheckInFlight = true
        get("subscriptions/$subscription/in-app-messages/previews") { result ->
            pendingCheckInFlight = false
            val body = (result as? PushApiService.Result.Success)?.body ?: run {
                val failure = result as PushApiService.Result.Failure
                AppPushService.log("IAM: pending previews could not be checked (${failure.code}) — ${failure.message}", LogLevel.DEBUG)
                return@get
            }
            val list = body.optJSONArray("previews") ?: return@get
            val pending = ArrayList<Pair<String, String>>() // id to expires_at
            for (i in 0 until list.length()) {
                val item = list.optJSONObject(i) ?: continue
                val id = (item.opt("preview_id") as? String)?.takeIf { PREVIEW_ID.matches(it) } ?: continue
                if (!isHandled(id)) pending += id to (item.opt("expires_at") as? String).orEmpty()
            }
            fetchNewest(pending.sortedBy { it.second }.map { it.first })
        }
    }

    /**
     * Several tests waiting (oldest first): only the newest shows. An older one is used only when
     * the newer can't be.
     */
    private fun fetchNewest(ids: List<String>) {
        val id = ids.lastOrNull() ?: return
        val older = ids.dropLast(1)
        AppPushService.log("IAM: pending test preview $id found — fetching.", LogLevel.INFO)
        fetch(id) { usable -> if (usable) older.forEach { markHandled(it) } else fetchNewest(older) }
    }

    private fun isHandled(previewId: String): Boolean = synchronized(handled) { previewId in handled }

    /** False when it already was. */
    private fun markHandled(previewId: String): Boolean = synchronized(handled) {
        handled.add(previewId).also {
            if (handled.size > MAX_HANDLED) handled.remove(handled.first())
        }
    }

    /** Fetches [previewId] unless it was already handled (S6). [done] gets false when it can't be shown. */
    private fun fetch(previewId: String, done: (usable: Boolean) -> Unit = {}) {
        if (!markHandled(previewId)) {
            AppPushService.log("IAM: test preview $previewId already handled — skipped.", LogLevel.DEBUG)
            return done(true)
        }
        val request = lastRequest.incrementAndGet()
        get("in-app-messages/previews/$previewId") { result -> done(onFetched(previewId, request, result)) }
    }

    /** The app came to the foreground: show a held preview if it is still fresh. Main thread. */
    fun onForeground() {
        val (message, receivedAt) = held ?: return
        held = null
        if (clock() - receivedAt <= HOLD_MS) show(message)
        else AppPushService.log("IAM: test preview ${message.id} expired while the app was in the background.", LogLevel.INFO)
    }

    private fun onFetched(previewId: String, request: Int, result: PushApiService.Result): Boolean {
        val body = (result as? PushApiService.Result.Success)?.body ?: run {
            val failure = result as PushApiService.Result.Failure
            AppPushService.log("IAM: test preview $previewId could not be fetched (${failure.code}) — ${failure.message}", LogLevel.WARN)
            // Not shown: the next pending check may fetch it again (a 404 means it expired).
            if (failure.code != 404) synchronized(handled) { handled.remove(previewId) }
            return false
        }
        // S6 returns the message item itself (§8.3); older drafts wrapped it in `in_app_message`.
        val item = body.optJSONObject("in_app_message") ?: body.takeIf { it.has("id") } ?: run {
            AppPushService.log("IAM: test preview $previewId — response has no message.", LogLevel.WARN)
            return false
        }
        item.put("is_preview", true)
        val parsed = IamMessageParser.parse(item)
        val message = parsed.message ?: run {
            AppPushService.log("IAM: test preview $previewId can't be shown — ${parsed.problems.joinToString("; ")}", LogLevel.WARN)
            return false
        }
        // A preview ignores its schedule and audience: only the content matters.
        val shown = message.copy(isPreview = true, delivery = message.delivery.copy(startAtMs = null, endAtMs = null))
        runOnMain(Runnable {
            if (request <= newestReceived) {
                AppPushService.log("IAM: test preview $previewId skipped — a newer one arrived first.", LogLevel.DEBUG)
            } else {
                newestReceived = request
                if (isForeground()) show(shown) else held = shown to clock()
            }
        })
        return true
    }

    companion object {
        const val PREVIEW_KEY = "aoa_iam_preview_id"
        const val HOLD_MS = 10 * 60 * 1000L
        private const val MAX_HANDLED = 100
        const val PENDING_CHECK_INTERVAL_MS = 2 * 60 * 1000L
        private val PREVIEW_ID = Regex("^[A-Za-z0-9_-]{1,128}$")

        /** The backend sends the id inside `additional_data` (a JSON string); a top-level key works too. */
        fun previewIdIn(data: Map<String, String>): String? {
            data[PREVIEW_KEY]?.takeIf { it.isNotBlank() }?.let { return it }
            val extra = data["additional_data"]?.takeIf { PREVIEW_KEY in it } ?: return null
            return runCatching { JSONObject(extra).opt(PREVIEW_KEY) as? String }.getOrNull()?.takeIf { it.isNotBlank() }
        }
    }
}
