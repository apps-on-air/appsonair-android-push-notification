package com.appsonair.apppush.iam.events

import com.appsonair.apppush.services.PushSessionService
import com.appsonair.apppush.AppPushService
import com.appsonair.apppush.IInAppMessageClickListener
import com.appsonair.apppush.IInAppMessageLifecycleListener
import com.appsonair.apppush.InAppMessage
import com.appsonair.apppush.InAppMessageActionType
import com.appsonair.apppush.InAppMessageClickEvent
import com.appsonair.apppush.InAppMessageClickResult
import com.appsonair.apppush.InAppMessageDidDismissEvent
import com.appsonair.apppush.InAppMessageDidDisplayEvent
import com.appsonair.apppush.InAppMessageDismissReason
import com.appsonair.apppush.InAppMessageUrlTarget
import com.appsonair.apppush.InAppMessageWillDismissEvent
import com.appsonair.apppush.InAppMessageWillDisplayEvent
import com.appsonair.apppush.LogLevel
import com.appsonair.apppush.PushError
import com.appsonair.apppush.iam.action.IamClickResult
import com.appsonair.apppush.iam.action.IamDismissReason
import com.appsonair.apppush.iam.action.IamErrorCode
import com.appsonair.apppush.iam.container.IamPresenterListener
import com.appsonair.apppush.iam.model.IamMessage
import com.appsonair.apppush.iam.queue.IamDisplayState
import java.util.UUID

/**
 * What one display tells the outside (§8.3, §8.10): the app's lifecycle and click listeners on
 * main, errors through `PushListener.onError`, and the S2–S5 events. Previews send no events;
 * nothing is recorded without consent (M37). Main thread.
 */
internal class IamPublicEvents(
    private val lifecycle: () -> List<IInAppMessageLifecycleListener>,
    private val clicks: () -> List<IInAppMessageClickListener>,
    private val state: IamDisplayState,
    private val queue: IamEventQueue?,
    /** For a message that does not say its own language. */
    private val language: () -> String?,
    private val consent: () -> Boolean,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val sessionId: () -> String? = { PushSessionService.backendSessionId },
    private val emitError: (PushError) -> Unit = { AppPushService.emitError(it) }
) : IamPresenterListener {

    /** Messages the app was told are displaying; only those get dismiss callbacks. */
    private val visible = mutableSetOf<String>()

    /** The `display_id` of each message's latest display. */
    private val displayIds = mutableMapOf<String, String>()

    override fun onWillDisplay(message: IamMessage): Boolean {
        visible += message.id
        val event = InAppMessageWillDisplayEvent(InAppMessage(message.id))
        each(lifecycle()) { it.onWillDisplay(event) }
        return !event.isPreventDefault
    }

    /** The app kept it from showing, so it gets no dismiss callbacks for it. */
    override fun onPrevented(message: IamMessage) { visible -= message.id }

    override fun onDisplayed(message: IamMessage, timeToVisibleMs: Long?) {
        val event = InAppMessageDidDisplayEvent(InAppMessage(message.id))
        each(lifecycle()) { it.onDidDisplay(event) }
        displayIds[message.id] = UUID.randomUUID().toString()
        val count = state[message.id]?.count ?: 1
        record(message, IamEventType.IMPRESSION, isFirst = count == 1, extras = buildMap {
            put("renderer", "html")
            timeToVisibleMs?.let { put("ttv_ms", it) }
        })
    }

    override fun onClickRecorded(message: IamMessage, result: IamClickResult) {
        if (message.isPreview || !consent()) return
        record(message, IamEventType.CLICK, isFirst = state.markClicked(message.id), extras = buildMap {
            put("action_id", result.actionId)
            put("action_type", result.actionType.name)
            result.pageId?.let { put("page_id", it) }
        })
    }

    override fun onClick(message: IamMessage, result: IamClickResult) {
        val event = InAppMessageClickEvent(InAppMessage(message.id), result.toPublic())
        each(clicks()) { it.onClick(event) }
    }

    override fun onPageView(message: IamMessage, pageId: String) =
        record(message, IamEventType.PAGE_VIEW, isFirst = false, extras = mapOf("page_id" to pageId))

    override fun onWillDismiss(message: IamMessage, reason: IamDismissReason) {
        if (message.id !in visible) return
        val event = InAppMessageWillDismissEvent(InAppMessage(message.id), reason.toPublic())
        each(lifecycle()) { it.onWillDismiss(event) }
    }

    override fun onDismissed(message: IamMessage, reason: IamDismissReason, wasDisplayed: Boolean) {
        if (!visible.remove(message.id)) return
        val event = InAppMessageDidDismissEvent(InAppMessage(message.id), reason.toPublic())
        each(lifecycle()) { it.onDidDismiss(event) }
        // A tap that closed it is already reported as the click.
        if (wasDisplayed && reason != IamDismissReason.ACTION) {
            record(message, IamEventType.DISMISS, isFirst = false, extras = mapOf("reason" to reason.name))
        }
    }

    override fun onError(message: IamMessage, code: IamErrorCode, detail: String) {
        val publicCode = when (code) {
            IamErrorCode.IAM_FETCH_FAILED -> PushError.Code.IAM_FETCH_FAILED
            IamErrorCode.IAM_RENDER_TIMEOUT -> PushError.Code.IAM_RENDER_TIMEOUT
            IamErrorCode.IAM_RENDER_FAILED -> PushError.Code.IAM_RENDER_FAILED
            IamErrorCode.IAM_ACTION_REJECTED -> PushError.Code.IAM_ACTION_REJECTED
            IamErrorCode.IAM_UNSUPPORTED_MESSAGE -> PushError.Code.IAM_UNSUPPORTED_MESSAGE
        }
        emitError(PushError(publicCode, "In-app message ${message.id}: $detail"))
    }

    private fun record(message: IamMessage, type: IamEventType, isFirst: Boolean, extras: Map<String, Any>) {
        if (message.isPreview || !consent()) return
        val q = queue ?: return
        val displayId = displayIds[message.id] ?: return // never visible
        q.enqueue(IamEvent(type, message.id, displayId, isFirst, message.language ?: language(), clock(), extras, sessionId()))
    }

    private inline fun <T> each(listeners: List<T>, call: (T) -> Unit) {
        for (l in listeners) {
            try {
                call(l)
            } catch (t: Throwable) {
                AppPushService.log("IAM: app listener threw — skipped.", LogLevel.ERROR, t)
            }
        }
    }
}

internal fun IamClickResult.toPublic() = InAppMessageClickResult(
    actionId = actionId,
    actionType = InAppMessageActionType.valueOf(actionType.name),
    url = url,
    urlTarget = urlTarget?.let { InAppMessageUrlTarget.valueOf(it.name) },
    pageId = pageId,
    customName = customName,
    customData = customData,
    closingMessage = closingMessage,
    inputs = inputs
)

internal fun IamDismissReason.toPublic() = InAppMessageDismissReason.valueOf(name)
