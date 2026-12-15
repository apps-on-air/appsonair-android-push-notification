package com.appsonair.apppush.iam.render

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import com.appsonair.apppush.AppPushService
import com.appsonair.apppush.LogLevel

/**
 * Holds at most one idle WebView and decides when one exists at all (§8.6):
 *
 * | Situation | Behaviour |
 * |---|---|
 * | IAM off | No WebView is ever created |
 * | IAM on, normal device | [warmUp] creates one when the main thread is idle, never in `initialize()` |
 * | Low-RAM device (`isLowRamDevice()` or < 4 GB) | No warm-up; [acquire] creates one when a message is about to show |
 * | Idle 5 min, `onTrimMemory(≥ RUNNING_LOW)`, app in background | The idle WebView is destroyed |
 * | After a message closes | Kept for the next one; on a low-RAM device only if more are queued ([release]) |
 * | WebView missing or updating | IAM rendering is off for the rest of the process ([isUnavailable]) |
 *
 * Main thread only, except [warmUp], which may be called from any thread.
 */
internal object IamWebViewPool : ComponentCallbacks2 {

    const val IDLE_TIMEOUT_MS = 5 * 60 * 1000L
    private const val LOW_RAM_BYTES = 4L * 1024 * 1024 * 1024

    private var appContext: Context? = null
    private var idle: IamWebView? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val destroyIdle = Runnable { dropIdle("idle for ${IDLE_TIMEOUT_MS / 60_000} min") }
    private var warmUpPending = false

    /** Set once creating a WebView failed: no message can be rendered in this process. */
    var isUnavailable = false
        private set

    // Test seams.
    internal var factory: (Context) -> IamWebView? = { IamWebView.create(it) }
    internal var lowRamCheck: (Context) -> Boolean = ::isLowRam
    /** The main thread's queue, whichever thread asks: WebViews belong to main. */
    internal var whenMainIdle: (Runnable) -> Unit = ::addMainIdleHandler

    private fun addMainIdleHandler(task: Runnable) {
        Looper.getMainLooper().queue.addIdleHandler { task.run(); false }
    }

    fun init(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext.also { it.registerComponentCallbacks(this) }
    }

    /**
     * IAM is on: create the WebView ahead of time so the first display is fast. Does nothing on
     * low-RAM devices, when one exists, or when WebView is unavailable.
     */
    fun warmUp() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { warmUp() }
            return
        }
        val context = appContext ?: return
        if (isUnavailable || idle != null || warmUpPending || lowRamCheck(context)) return
        warmUpPending = true
        // After the app's first frame, when main has nothing else to do.
        whenMainIdle(Runnable {
            warmUpPending = false
            if (idle == null && !isUnavailable) {
                create(context)?.let { park(it) }
                AppPushService.log("IAM: WebView warmed up.", LogLevel.DEBUG)
            }
        })
    }

    /** A WebView for the next message: the warm one, or a new one. Null when WebView is unavailable. */
    fun acquire(): IamWebView? {
        val context = appContext ?: return null
        if (isUnavailable) return null
        mainHandler.removeCallbacks(destroyIdle)
        idle?.let { idle = null; if (!it.isDestroyed) return it }
        return create(context)
    }

    /**
     * The message using [webView] closed. Keep it for the next one: a new WebView costs a renderer
     * start, the main part of a message's time to show. On a low-RAM device, where a renderer's
     * tens of MB matter more (POC: ~36 MB on a Redmi 6), only when [moreQueued]. The idle one is
     * still dropped after 5 min, on memory trim and in the background.
     */
    fun release(webView: IamWebView, moreQueued: Boolean) {
        if (webView.isDestroyed) return
        val context = appContext
        val keep = moreQueued || (context != null && !lowRamCheck(context))
        if (keep && idle == null) {
            webView.reset()
            park(webView)
        } else {
            webView.destroy()
        }
    }

    private fun create(context: Context): IamWebView? {
        val created = factory(context)
        if (created == null) {
            isUnavailable = true
            return null
        }
        created.onProcessGone = { if (idle === created) idle = null }
        return created
    }

    private fun park(webView: IamWebView) {
        idle = webView
        mainHandler.removeCallbacks(destroyIdle)
        mainHandler.postDelayed(destroyIdle, IDLE_TIMEOUT_MS)
    }

    private fun dropIdle(reason: String) {
        mainHandler.removeCallbacks(destroyIdle)
        val webView = idle ?: return
        idle = null
        webView.destroy()
        AppPushService.log("IAM: idle WebView destroyed ($reason).", LogLevel.DEBUG)
    }

    /** RUNNING_LOW and above, including UI_HIDDEN when the app goes to the background. */
    override fun onTrimMemory(level: Int) {
        @Suppress("DEPRECATION")
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) mainHandler.post { dropIdle("trim memory $level") }
    }

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() {
        mainHandler.post { dropIdle("low memory") }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {}

    private fun isLowRam(context: Context): Boolean {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return true
        if (am.isLowRamDevice) return true
        val info = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        return info.totalMem in 1 until LOW_RAM_BYTES
    }

    /** Back to a fresh process. Tests only. */
    internal fun resetForTests() {
        idle?.destroy()
        idle = null
        mainHandler.removeCallbacks(destroyIdle)
        appContext?.unregisterComponentCallbacks(this)
        appContext = null
        isUnavailable = false
        warmUpPending = false
        factory = { IamWebView.create(it) }
        lowRamCheck = ::isLowRam
        whenMainIdle = ::addMainIdleHandler
    }
}
