package com.appsonair.apppush.iam.render

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.appsonair.apppush.AppPushService
import com.appsonair.apppush.LogLevel
import com.appsonair.apppush.PushDeviceInfo

/**
 * Renders one message's HTML off screen and reports when it can be shown (§8.6):
 *
 * 1. [render] takes a WebView from [IamWebViewPool], prepares the document (CSP, bootstrap with
 *    `init`, theme) and starts loading. The container (A7) attaches the returned view invisible,
 *    without touch or accessibility, at the largest size the card may take.
 * 2. The page calls `rendered(height)`: [IamRenderListener.onRendered]. The container sizes the
 *    card, reveals it and counts the display. [timeToVisibleMs] is the load-to-rendered time
 *    for the impression's `ttv_ms`.
 * 3. No `rendered` within 5 s, a fatal page error, a failed load or a dead renderer:
 *    [IamRenderListener.onRenderFailed]. The WebView is already destroyed; nothing was seen.
 * 4. When the message closes, [dismiss] hands the WebView back to the pool.
 *
 * Main thread only. One instance per display.
 */
internal class IamHtmlRenderer(
    private val listener: IamRenderListener,
    private val pool: IamWebViewPool = IamWebViewPool,
    private val schedule: (Long, Runnable) -> Cancellable = ::postDelayed,
    private val clock: () -> Long = { SystemClock.uptimeMillis() }
) {
    private var webView: IamWebView? = null
    private var session: IamRenderSession? = null
    private var loadStartedAt = 0L

    /** Load start to `rendered`, once rendered. */
    var timeToVisibleMs: Long? = null
        private set

    /**
     * Starts rendering [html]. Returns the view to attach, or null when WebView is unavailable
     * (the failure has then already been reported).
     */
    fun render(
        html: String,
        env: IamRenderEnvironment,
        language: String,
        position: String,
        isPreview: Boolean = false
    ): IamWebView? {
        check(webView == null) { "render() once per display" }
        val view = pool.acquire() ?: run {
            listener.onRenderFailed(RenderFailure.WEBVIEW_UNAVAILABLE, "no WebView on this device")
            return null
        }
        webView = view
        val session = IamRenderSession(Relay(), schedule, clock).also { this.session = it }
        val init = BridgeProtocol.initPayload(env, language, isPreview, position, PushDeviceInfo.SDK_VERSION)
        val document = IamHtmlDocument.prepare(html, IamBridgeScript.build(init), env.theme)
        AppPushService.log("IAM: rendering message HTML (${html.length} chars).", LogLevel.DEBUG)
        AppPushService.log("IAM: message HTML:\n$html", LogLevel.VERBOSE)
        loadStartedAt = clock()
        // The system font scale, unless the page scales its own text by init.font_scale (decision 5).
        val textScale = if (IamHtmlDocument.pageScalesText(html)) 1f else env.fontScale
        view.load(document, session, textScale)
        return view
    }

    /** Rotation, IME, split screen: new viewport and safe area for the page. */
    fun updateInsets(env: IamRenderEnvironment) = webView?.send(BridgeProtocol.insets(env))

    /** A `GO_TO_PAGE` / `NEXT_PAGE` action from `actions[]` (§4.3). */
    fun goToPage(pageId: String) = webView?.send(BridgeProtocol.goToPage(pageId))
    fun nextPage() = webView?.send(BridgeProtocol.nextPage())

    /** Starts a screen reader at the message's title. */
    fun focusTitle() = webView?.focusTitle()

    /** The host app's theme changed while showing (M16). */
    fun setTheme(theme: String) = webView?.send(BridgeProtocol.theme(theme))

    /** The message moved to another Activity: dialogs and the IME follow it. */
    fun attachContext(activity: android.app.Activity) = webView?.attachContext(activity)

    /** App to background / foreground while showing. */
    fun setVisible(visible: Boolean) = webView?.setVisible(visible)

    /** The message started closing: the page hears `visibility: false` (§5.3) so it stops media. */
    fun notifyClosing() = webView?.send(BridgeProtocol.visibility(false))

    /**
     * The message is closing. The page is ignored from now on; the WebView goes back to the pool
     * for the next message ([IamWebViewPool.release] decides, [moreQueued] counts on low-RAM devices).
     */
    fun dismiss(moreQueued: Boolean) {
        session?.end()
        session = null
        webView?.let { pool.release(it, moreQueued) }
        webView = null
    }

    /** Forwards session events; tears the WebView down on failure before reporting it. */
    private inner class Relay : IamRenderListener {
        override fun onRendered(message: BridgeMessage.Rendered) {
            timeToVisibleMs = clock() - loadStartedAt
            listener.onRendered(message)
        }
        override fun onResize(height: Int) = listener.onResize(height)
        override fun onAction(actionId: String, pageId: String?, inputs: Map<String, String>) =
            listener.onAction(actionId, pageId, inputs)
        override fun onPageView(pageId: String) = listener.onPageView(pageId)
        override fun onCloseRequested() = listener.onCloseRequested()
        override fun onRenderFailed(failure: RenderFailure, detail: String) {
            // Never reused after a failure: its page or renderer may be in any state.
            webView?.destroy()
            webView = null
            session = null
            listener.onRenderFailed(failure, detail)
        }
    }

    private companion object {
        val mainHandler by lazy { Handler(Looper.getMainLooper()) }

        fun postDelayed(delayMs: Long, task: Runnable): Cancellable {
            mainHandler.postDelayed(task, delayMs)
            return Cancellable { mainHandler.removeCallbacks(task) }
        }
    }
}
