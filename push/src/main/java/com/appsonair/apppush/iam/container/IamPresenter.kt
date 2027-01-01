package com.appsonair.apppush.iam.container

import android.app.Activity
import android.os.SystemClock
import com.appsonair.apppush.AppPushService
import com.appsonair.apppush.LogLevel
import com.appsonair.apppush.PushInternalHooks
import com.appsonair.apppush.PushInternalListener
import com.appsonair.apppush.iam.action.AndroidActionEffects
import com.appsonair.apppush.iam.action.IamActionEffects
import com.appsonair.apppush.iam.action.IamActionExecutor
import com.appsonair.apppush.iam.action.IamActionHost
import com.appsonair.apppush.iam.action.IamClickResult
import com.appsonair.apppush.iam.action.IamDismissReason
import com.appsonair.apppush.iam.action.IamErrorCode
import com.appsonair.apppush.iam.model.IamMessage
import com.appsonair.apppush.iam.render.BridgeMessage
import com.appsonair.apppush.iam.render.IamHtmlRenderer
import com.appsonair.apppush.iam.render.IamRenderEnvironment
import com.appsonair.apppush.iam.render.IamRenderListener
import com.appsonair.apppush.iam.render.RenderFailure

/** What one display reports. The display queue and events (A5, A8) implement it. Main thread. */
internal interface IamPresenterListener {
    /** `rendered` arrived; the message is about to appear. False = the app prevented it. */
    fun onWillDisplay(message: IamMessage): Boolean = true
    /** The app prevented the display: nothing was seen, nothing is counted. [onDismissed] follows. */
    fun onPrevented(message: IamMessage) {}
    /** `rendered` arrived and the message is on screen: count the impression. */
    fun onDisplayed(message: IamMessage, timeToVisibleMs: Long?) {}
    fun onClickRecorded(message: IamMessage, result: IamClickResult) {}
    fun onClick(message: IamMessage, result: IamClickResult) {}
    fun onPageView(message: IamMessage, pageId: String) {}
    fun onWillDismiss(message: IamMessage, reason: IamDismissReason) {}
    /** Gone from the screen. [wasDisplayed] false = it never became visible: no impression. */
    fun onDismissed(message: IamMessage, reason: IamDismissReason, wasDisplayed: Boolean) {}
    fun onError(message: IamMessage, code: IamErrorCode, detail: String) {}
}

/**
 * Shows one message (§8.6, §8.8, §8.9): renders it off screen in [IamHtmlRenderer], frames it in
 * an [IamContainer] on the resumed Activity, runs taps through [IamActionExecutor], follows the
 * user across Activities and tears everything down when it closes. One instance per display.
 */
internal class IamPresenter(
    private val message: IamMessage,
    private val listener: IamPresenterListener,
    private val language: String,
    /** True when another message waits: the WebView is kept for it. */
    private val moreQueued: () -> Boolean = { false },
    effects: IamActionEffects? = null,
    private val clock: () -> Long = { SystemClock.uptimeMillis() },
    rendererFactory: (IamRenderListener) -> IamHtmlRenderer = { IamHtmlRenderer(it) }
) : IamActionHost {

    enum class State { IDLE, RENDERING, SHOWN, DISMISSING, ENDED }

    var state = State.IDLE
        private set

    private val renderer = rendererFactory(RenderRelay())
    private var container: IamContainer? = null
    private var effects: IamActionEffects? = effects
    private var executor: IamActionExecutor? = null
    private var foreground = true

    /** Starts the display on [activity]. False when it could not even start (no WebView). */
    fun show(activity: Activity): Boolean {
        check(state == State.IDLE) { "show() once per display" }
        state = State.RENDERING
        val fx = effects ?: AndroidActionEffects(activity.applicationContext).also { effects = it }
        executor = IamActionExecutor(message, this, fx, clock)

        // Size the page for the card it will sit in before it starts laying out.
        val probe = IamContainer.withSafeArea(IamRenderEnvironment.from(activity), activity, message.position)
        val webView = renderer.render(message.html, probe, language, message.position.name, message.isPreview)
            ?: return false // onRenderFailed already ended the display
        val c = IamContainer(message.position, message.style, webView.view, ContainerRelay(), clock)
        container = c
        webView.attachContext(activity)
        c.attach(activity)
        renderer.updateInsets(c.environment())
        PushInternalHooks.add(lifecycle)
        return true
    }

    // ---- IamActionHost -----------------------------------------------------------------------

    override val isBusy: Boolean get() = state != State.SHOWN || container?.isDragging == true

    override fun startDismiss(reason: IamDismissReason) {
        if (state == State.DISMISSING || state == State.ENDED) return
        val wasDisplayed = state == State.SHOWN
        state = State.DISMISSING
        PushInternalHooks.remove(lifecycle)
        if (wasDisplayed) renderer.notifyClosing()
        listener.onWillDismiss(message, reason)
        val c = container
        val finish = {
            renderer.dismiss(moreQueued())
            container = null
            state = State.ENDED
            listener.onDismissed(message, reason, wasDisplayed)
        }
        if (c == null) finish() else c.dismiss(immediately = !wasDisplayed, onEnd = finish)
    }

    override fun goToPage(pageId: String) { renderer.goToPage(pageId) }
    override fun nextPage() { renderer.nextPage() }
    override fun recordClick(result: IamClickResult) = listener.onClickRecorded(message, result)
    override fun notifyClick(result: IamClickResult) = listener.onClick(message, result)
    override fun reportError(code: IamErrorCode, message: String) = listener.onError(this.message, code, message)

    // ---- renderer -----------------------------------------------------------------------------

    private inner class RenderRelay : IamRenderListener {
        override fun onRendered(message: BridgeMessage.Rendered) {
            if (state != State.RENDERING) return
            val proceed = listener.onWillDisplay(this@IamPresenter.message)
            // The app may have paused IAM or withdrawn consent in there, which already ended this
            // display: it was never seen and must not be counted.
            if (state != State.RENDERING) return
            if (!proceed) {
                listener.onPrevented(this@IamPresenter.message)
                startDismiss(IamDismissReason.SYSTEM)
                return
            }
            state = State.SHOWN
            // The page is loaded now, so this reaches it: insets that came while it loaded were
            // sent before it could listen (full screen safe area).
            // The same goes for a theme that changed meanwhile.
            container?.environment()?.let {
                renderer.updateInsets(it)
                renderer.setTheme(it.theme)
            }
            container?.reveal(message.height)
            container?.setForeground(foreground)
            listener.onDisplayed(this@IamPresenter.message, renderer.timeToVisibleMs)
            if (state != State.SHOWN) return // didDisplay closed it straight away
            // `rendered` counts the first page view too (§5.3); later page_views are deduped per page.
            message.pageId?.let { listener.onPageView(this@IamPresenter.message, it) }
        }

        override fun onResize(height: Int) { container?.resize(height) }

        override fun onAction(actionId: String, pageId: String?, inputs: Map<String, String>) {
            executor?.onAction(actionId, pageId, inputs)
        }

        override fun onPageView(pageId: String) {
            if (state == State.SHOWN) listener.onPageView(this@IamPresenter.message, pageId)
        }

        override fun onCloseRequested() {
            if (state == State.SHOWN) startDismiss(IamDismissReason.CLOSE_BUTTON)
        }

        override fun onRenderFailed(failure: RenderFailure, detail: String) {
            val code = if (failure == RenderFailure.TIMEOUT) IamErrorCode.IAM_RENDER_TIMEOUT else IamErrorCode.IAM_RENDER_FAILED
            AppPushService.log("IAM: message ${message.id} failed to show — $failure: $detail", LogLevel.WARN)
            listener.onError(message, code, "$failure: $detail")
            startDismiss(IamDismissReason.SYSTEM)
        }
    }

    // ---- container ----------------------------------------------------------------------------

    private inner class ContainerRelay : IamContainerListener {
        override fun onDismissRequested(reason: IamDismissReason) {
            if (state == State.SHOWN) startDismiss(reason)
        }

        override fun onScreenReaderEntered() { renderer.focusTitle() }

        override fun onEnvironmentChanged(env: IamRenderEnvironment) {
            renderer.updateInsets(env)
            renderer.setTheme(env.theme)
        }
    }

    // ---- Activity changes ---------------------------------------------------------------------

    private val lifecycle = object : PushInternalListener {
        override fun onActivityResumed(activity: Activity) = onMain {
            val c = container ?: return@onMain
            if (c.attachedActivity !== activity) {
                renderer.attachContext(activity)
                c.moveTo(activity)
            }
            if (!foreground) {
                foreground = true
                renderer.setVisible(true)
                c.setForeground(true)
            }
        }

        override fun onActivityPaused(activity: Activity) = onMain {
            val c = container ?: return@onMain
            if (c.attachedActivity !== activity) return@onMain
            // Another Activity may resume next (then we move); if none does, we are in the background.
            foregroundCheck(activity)
        }
    }

    /** Paused with nothing resumed shortly after: the app went to the background. */
    private fun foregroundCheck(paused: Activity) {
        container?.attachedActivity?.window?.decorView?.postDelayed({
            val c = container ?: return@postDelayed
            if (AppPushService.resumedActivity == null && c.attachedActivity === paused && foreground) {
                foreground = false
                renderer.setVisible(false)
                c.setForeground(false)
            }
        }, BACKGROUND_GRACE_MS)
    }

    private inline fun onMain(crossinline block: () -> Unit) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) block()
        else android.os.Handler(android.os.Looper.getMainLooper()).post { block() }
    }

    private companion object {
        const val BACKGROUND_GRACE_MS = 700L
    }
}
