package com.appsonair.apppush.iam.events

import com.appsonair.apppush.AppPushService
import com.appsonair.apppush.LogLevel
import com.appsonair.apppush.iam.model.IamMessage
import com.appsonair.apppush.iam.model.IamMessageParser
import com.appsonair.apppush.services.PushApiService

/**
 * Test previews (§8.11, P10): the console's "Send test" pushes `aoa_iam_preview_id`; the SDK takes
 * that push before any host listener, fetches the message (S6) and shows it at once, ignoring
 * triggers, frequency, audience and `paused`, with no events. In the background it is held for
 * 10 minutes and shown on the next foreground.
 */
internal class IamPreviews(
    private val show: (IamMessage) -> Unit,
    private val isForeground: () -> Boolean,
    private val runOnMain: (Runnable) -> Unit,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val get: (path: String, (PushApiService.Result) -> Unit) -> Unit = { path, done -> PushApiService.get(path, done) }
) {
    private var held: Pair<IamMessage, Long>? = null

    /** From the FCM service, any thread. True = the push was a preview and is consumed. */
    fun handlePush(data: Map<String, String>): Boolean {
        val previewId = data[PREVIEW_KEY]?.takeIf { it.isNotBlank() } ?: return false
        if (!PREVIEW_ID.matches(previewId)) {
            AppPushService.log("IAM: preview push with a malformed id ignored.", LogLevel.WARN)
            return true
        }
        AppPushService.log("IAM: test preview $previewId received — fetching.", LogLevel.INFO)
        get("in-app-messages/previews/$previewId") { result -> onFetched(previewId, result) }
        return true
    }

    /** The app came to the foreground: show a held preview if it is still fresh. Main thread. */
    fun onForeground() {
        val (message, receivedAt) = held ?: return
        held = null
        if (clock() - receivedAt <= HOLD_MS) show(message)
        else AppPushService.log("IAM: test preview ${message.id} expired while the app was in the background.", LogLevel.INFO)
    }

    private fun onFetched(previewId: String, result: PushApiService.Result) {
        val body = (result as? PushApiService.Result.Success)?.body ?: run {
            val failure = result as PushApiService.Result.Failure
            AppPushService.log("IAM: test preview $previewId could not be fetched (${failure.code}) — ${failure.message}", LogLevel.WARN)
            return
        }
        val item = body.optJSONObject("in_app_message") ?: run {
            AppPushService.log("IAM: test preview $previewId — response has no in_app_message.", LogLevel.WARN)
            return
        }
        item.put("is_preview", true)
        val parsed = IamMessageParser.parse(item)
        val message = parsed.message ?: run {
            AppPushService.log("IAM: test preview $previewId can't be shown — ${parsed.problems.joinToString("; ")}", LogLevel.WARN)
            return
        }
        // A preview ignores its schedule and audience: only the content matters.
        val shown = message.copy(isPreview = true, delivery = message.delivery.copy(startAtMs = null, endAtMs = null))
        runOnMain(Runnable {
            if (isForeground()) show(shown) else held = shown to clock()
        })
    }

    companion object {
        const val PREVIEW_KEY = "aoa_iam_preview_id"
        const val HOLD_MS = 10 * 60 * 1000L
        private val PREVIEW_ID = Regex("^[A-Za-z0-9_-]{1,128}$")
    }
}
