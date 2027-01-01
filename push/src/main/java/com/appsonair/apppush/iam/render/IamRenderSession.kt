package com.appsonair.apppush.iam.render

import com.appsonair.apppush.AppPushService
import com.appsonair.apppush.LogLevel

/** Why a message never became visible, or was torn down while showing. */
internal enum class RenderFailure {
    /** No `rendered` within 5 s (`IAM_RENDER_TIMEOUT`). */
    TIMEOUT,
    /** The page reported a fatal error before `rendered`. */
    FATAL_ERROR,
    /** More than 3 rejected bridge messages before `rendered`. */
    TOO_MANY_REJECTED,
    /** The main document failed to load. */
    LOAD_ERROR,
    /** The WebView renderer process died. */
    PROCESS_GONE,
    /** No WebView on this device, or it is updating. */
    WEBVIEW_UNAVAILABLE
}

/** What a render session tells its owner (the presenter, A7/A8). Always called on the main thread. */
internal interface IamRenderListener {
    /** The page is laid out; size the card to [message].height and show it. Called once. */
    fun onRendered(message: BridgeMessage.Rendered)
    fun onResize(height: Int)
    /** The page named an action. The owner looks it up in `actions[]` and rejects unknown ids (M7). */
    fun onAction(actionId: String, pageId: String?, inputs: Map<String, String>)
    /** First view of [pageId] in this display (the first page is reported with `rendered`). */
    fun onPageView(pageId: String)
    /** The page's close button. */
    fun onCloseRequested()
    /** The message must be torn down. Before [onRendered] it was never seen: no impression. */
    fun onRenderFailed(failure: RenderFailure, detail: String)
}

/** A cancellable delayed task. */
internal fun interface Cancellable { fun cancel() }

/**
 * One display's bridge state (§5.3, §8.6): LOADING until `rendered`, then SHOWN, then ENDED.
 *
 * - `rendered` within [timeoutMs] or the display fails with [RenderFailure.TIMEOUT].
 * - Before `rendered`, only `rendered`, `error` and `log` mean anything; a fatal error or more
 *   than [MAX_REJECTED_BEFORE_RENDERED] rejected messages fail the render.
 * - A second `rendered` is treated as a resize.
 * - More than 50 messages a second are dropped.
 * - After [end] or a failure, everything is ignored.
 *
 * Not thread-safe: feed it from the main thread only.
 */
internal class IamRenderSession(
    private val listener: IamRenderListener,
    private val schedule: (delayMs: Long, task: Runnable) -> Cancellable,
    clock: () -> Long,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS
) {
    enum class State { IDLE, LOADING, SHOWN, ENDED }

    var state = State.IDLE
        private set

    private val limiter = BridgeRateLimiter(clock = clock)
    private var rejectedBeforeRendered = 0
    private val pagesSeen = mutableSetOf<String>()
    private var timeout: Cancellable? = null

    /** Call when the load starts. */
    fun start() {
        check(state == State.IDLE) { "start() once per session" }
        state = State.LOADING
        timeout = schedule(timeoutMs, Runnable {
            if (state == State.LOADING) fail(RenderFailure.TIMEOUT, "no rendered within ${timeoutMs}ms")
        })
    }

    /** A raw envelope from the page. */
    fun onPageMessage(raw: String?) {
        if (state == State.ENDED || state == State.IDLE) return
        if (!limiter.tryAcquire()) {
            reject("more than 50 messages per second")
            return
        }
        when (val parsed = BridgeProtocol.parse(raw)) {
            is BridgeProtocol.Parsed.Rejected -> reject(parsed.reason)
            is BridgeProtocol.Parsed.Ok -> handle(parsed.message)
        }
    }

    private fun handle(message: BridgeMessage) {
        if (message is BridgeMessage.Log) {
            AppPushService.log("IAM page [${message.level}]: ${message.message}", LogLevel.VERBOSE)
            return
        }
        if (state == State.LOADING) {
            when (message) {
                is BridgeMessage.Rendered -> {
                    state = State.SHOWN
                    timeout?.cancel()
                    message.pageId?.let { pagesSeen += it }
                    listener.onRendered(message)
                }
                is BridgeMessage.Error -> if (message.fatal) fail(RenderFailure.FATAL_ERROR, message.message)
                else AppPushService.log("IAM page error: ${message.message}", LogLevel.DEBUG)
                // Not visible yet: nothing the user could have tapped.
                else -> AppPushService.log("IAM: ${message.javaClass.simpleName} before rendered — ignored.", LogLevel.DEBUG)
            }
            return
        }
        when (message) {
            is BridgeMessage.Rendered -> listener.onResize(message.height)
            is BridgeMessage.Resize -> listener.onResize(message.height)
            is BridgeMessage.Action -> listener.onAction(message.actionId, message.pageId, message.inputs)
            is BridgeMessage.PageView -> if (pagesSeen.add(message.pageId)) listener.onPageView(message.pageId)
            BridgeMessage.Close -> listener.onCloseRequested()
            is BridgeMessage.Error -> AppPushService.log("IAM page error: ${message.message}", LogLevel.DEBUG)
            is BridgeMessage.Log -> Unit
        }
    }

    private fun reject(reason: String) {
        AppPushService.log("IAM: bridge message rejected — $reason", LogLevel.DEBUG)
        if (state == State.LOADING && ++rejectedBeforeRendered > MAX_REJECTED_BEFORE_RENDERED) {
            fail(RenderFailure.TOO_MANY_REJECTED, "more than $MAX_REJECTED_BEFORE_RENDERED rejected messages before rendered")
        }
    }

    /** External failure: load error, renderer gone. Reported once. */
    fun fail(failure: RenderFailure, detail: String) {
        if (state == State.ENDED) return
        state = State.ENDED
        timeout?.cancel()
        AppPushService.log("IAM: render failed ($failure) — $detail", LogLevel.WARN)
        listener.onRenderFailed(failure, detail)
    }

    /** The message is being dismissed: ignore anything the page sends from now on. */
    fun end() {
        state = State.ENDED
        timeout?.cancel()
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 5_000L
        const val MAX_REJECTED_BEFORE_RENDERED = 3
    }
}
