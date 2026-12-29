package com.appsonair.apppush.iam.render

import android.annotation.SuppressLint
import android.content.Context
import android.content.MutableContextWrapper
import android.content.pm.ApplicationInfo
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewFeature
import com.appsonair.apppush.AppPushService
import com.appsonair.apppush.LogLevel
import com.appsonair.apppush.PushDebug
import java.io.ByteArrayInputStream
import kotlin.math.roundToInt

/**
 * A WebView set up to show one in-app message at a time, failing closed (§8.7):
 *
 * - Served by `WebViewAssetLoader` at `https://appassets.androidplatform.net/iam/{n}/index.html`,
 *   so the page has a real https origin that no other content shares. Only the current document
 *   is served there; every other path on that host is a 404.
 * - Every navigation after the first document is blocked; no windows, dialogs, file or content
 *   access, DOM storage, geolocation, mixed content or third-party cookies.
 * - Algorithmic darkening off: the message's own theme decides (M16).
 * - `textZoom` follows the system font scale, or stays 100 when the page scales its own text
 *   (`<meta name="aoa-font-scale" content="page">`, see [IamHtmlDocument.pageScalesText]).
 * - A dead renderer process is reported and never crashes the app.
 *
 * Built inside a [MutableContextWrapper] on the application context, so it can be moved between
 * Activities without reloading: the Activity is swapped in only while the message shows (§8.6).
 * Can be reused for several messages: [load] replaces the document and the session it talks to.
 */
internal class IamWebView private constructor(
    private val contextWrapper: MutableContextWrapper,
    val view: WebView
) {
    private val appContext: Context = contextWrapper.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    /** The display this WebView is currently talking to; null between messages. */
    private var session: IamRenderSession? = null
    private var document: String? = null
    private var loadSeq = 0
    var isDestroyed = false
        private set

    /** Called after the renderer process died; the owner drops this WebView. */
    var onProcessGone: (() -> Unit)? = null

    private val assetLoader = WebViewAssetLoader.Builder()
        .addPathHandler(PATH_PREFIX) { path -> serve(path) }
        .build()

    private fun serve(path: String): WebResourceResponse {
        val doc = document
        // Only "{n}/index.html" of the current load; anything else on our host is not there.
        if (doc == null || path != "$loadSeq/index.html") {
            return WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
        }
        return WebResourceResponse(
            "text/html", "utf-8", 200, "OK",
            mapOf("Cache-Control" to "no-store"),
            ByteArrayInputStream(doc.toByteArray(Charsets.UTF_8))
        )
    }

    /** Loads [preparedHtml] (from [IamHtmlDocument.prepare]) for [session]. Main thread. */
    /** [textScale]: what `textZoom` applies; 1 when the page scales its own text. */
    fun load(preparedHtml: String, session: IamRenderSession, textScale: Float) {
        check(!isDestroyed) { "load() after destroy()" }
        this.session = session
        document = preparedHtml
        loadSeq++
        view.settings.textZoom = (textScale * 100).roundToInt().coerceIn(50, 300)
        session.start()
        view.loadUrl("https://${WebViewAssetLoader.DEFAULT_DOMAIN}$PATH_PREFIX$loadSeq/index.html")
    }

    /** Sends an envelope built by [BridgeProtocol] to the page. Main thread. */
    fun send(envelope: String) {
        if (isDestroyed) return
        view.evaluateJavascript(BridgeProtocol.deliveryScript(envelope), null)
    }

    /** For screen readers, which follow the page's focus: puts it on the message's title. */
    fun focusTitle() {
        if (isDestroyed) return
        view.evaluateJavascript(IamBridgeScript.FOCUS_TITLE, null)
    }

    /** Background/foreground: tell the page and pause media and timers. */
    fun setVisible(visible: Boolean) {
        if (isDestroyed) return
        send(BridgeProtocol.visibility(visible))
        if (visible) view.onResume() else view.onPause()
    }

    /** Swap the host Activity in while showing, so dialogs and IME work; null puts the app context back. */
    fun attachContext(activityContext: Context?) {
        contextWrapper.baseContext = activityContext ?: appContext
    }

    /** Ends the current message and blanks the page, keeping the WebView for the next one. */
    fun reset() {
        if (isDestroyed) return
        session?.end()
        session = null
        document = null
        attachContext(null)
        view.loadUrl("about:blank")
    }

    fun destroy() {
        if (isDestroyed) return
        isDestroyed = true
        session?.end()
        session = null
        document = null
        (view.parent as? android.view.ViewGroup)?.removeView(view)
        attachContext(null)
        runCatching {
            view.stopLoading()
            view.removeJavascriptInterface(IamBridgeScript.NATIVE_NAME)
            view.destroy()
        }
    }

    /** JS → native. Binder thread: hop to main before touching the session. */
    private inner class JsBridge {
        @JavascriptInterface
        fun postMessage(json: String?) {
            mainHandler.post { if (!isDestroyed) session?.onPageMessage(json) }
        }
    }

    private inner class Client : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
            assetLoader.shouldInterceptRequest(request.url)

        // The first document is loaded with loadUrl(), which never comes here. Anything that
        // does is the page trying to navigate: links, forms, location changes.
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            AppPushService.log("IAM: navigation blocked.", LogLevel.DEBUG)
            AppPushService.log("IAM: blocked navigation to ${request.url}", LogLevel.VERBOSE)
            return true
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame && request.url.host == WebViewAssetLoader.DEFAULT_DOMAIN) {
                session?.fail(RenderFailure.LOAD_ERROR, "main document: ${error.errorCode} ${error.description}")
            }
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            if (request.isForMainFrame && request.url.host == WebViewAssetLoader.DEFAULT_DOMAIN) {
                session?.fail(RenderFailure.LOAD_ERROR, "main document: HTTP ${response.statusCode}")
            }
        }

        // Returning true keeps the app alive when the renderer dies; this WebView is unusable after.
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            val crashed = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && detail.didCrash()
            AppPushService.log("IAM: WebView renderer gone (crashed=$crashed).", LogLevel.WARN)
            val current = session
            session = null
            current?.fail(RenderFailure.PROCESS_GONE, "renderer gone, crashed=$crashed")
            destroy()
            onProcessGone?.invoke()
            return true
        }
    }

    private class Chrome : WebChromeClient() {
        override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message): Boolean = false
        override fun onJsAlert(view: WebView, url: String, message: String, result: JsResult): Boolean { result.cancel(); return true }
        override fun onJsConfirm(view: WebView, url: String, message: String, result: JsResult): Boolean { result.cancel(); return true }
        override fun onJsPrompt(view: WebView, url: String, message: String, defaultValue: String?, result: JsPromptResult): Boolean { result.cancel(); return true }
        override fun onJsBeforeUnload(view: WebView, url: String, message: String, result: JsResult): Boolean { result.confirm(); return true }
        override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) = callback.invoke(origin, false, false)
        override fun onPermissionRequest(request: PermissionRequest) = request.deny()
        override fun onConsoleMessage(message: ConsoleMessage): Boolean {
            AppPushService.log("IAM console [${message.messageLevel()}]: ${message.message()}", LogLevel.VERBOSE)
            return true
        }
    }

    companion object {
        private const val PATH_PREFIX = "/iam/"

        /**
         * Builds a configured WebView, or returns null when the device has none or it is being
         * updated. The caller then turns IAM off for the process (§8.7).
         */
        @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
        fun create(appContext: Context): IamWebView? {
            val wrapper = MutableContextWrapper(appContext.applicationContext)
            val view = try {
                WebView(wrapper)
            } catch (t: Throwable) {
                // AndroidRuntimeException / MissingWebViewPackageException while WebView updates.
                AppPushService.log("IAM: WebView unavailable — in-app messages are off for this run.", LogLevel.WARN, t)
                return null
            }
            return try {
                IamWebView(wrapper, view).also { it.configure() }
            } catch (t: Throwable) {
                AppPushService.log("IAM: WebView setup failed — in-app messages are off for this run.", LogLevel.WARN, t)
                runCatching { view.destroy() }
                null
            }
        }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private fun configure() {
        with(view.settings) {
            javaScriptEnabled = true
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            domStorageEnabled = false
            databaseEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            mediaPlaybackRequiresUserGesture = true
            setGeolocationEnabled(false)
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            saveFormData = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) safeBrowsingEnabled = true
        }
        // Best effort: a WebView can list a feature and still refuse the call. Darkening left on
        // is a cosmetic problem, not a reason to turn in-app messages off.
        runCatching {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
                WebSettingsCompat.setAlgorithmicDarkeningAllowed(view.settings, false)
            } else if (WebViewFeature.isFeatureSupported(WebViewFeature.FORCE_DARK)) {
                WebSettingsCompat.setForceDark(view.settings, WebSettingsCompat.FORCE_DARK_OFF)
            }
        }.onFailure { AppPushService.log("IAM: could not turn off WebView darkening — ${it.message}", LogLevel.DEBUG) }
        CookieManager.getInstance().setAcceptThirdPartyCookies(view, false)

        view.setBackgroundColor(Color.TRANSPARENT)
        view.overScrollMode = View.OVER_SCROLL_NEVER
        view.isHorizontalScrollBarEnabled = false
        view.isLongClickable = false
        view.setOnLongClickListener { true } // no text-selection or link-preview menu
        view.webViewClient = Client()
        view.webChromeClient = Chrome()
        view.addJavascriptInterface(JsBridge(), IamBridgeScript.NATIVE_NAME)

        // Process-wide switch: only ever turned on, and only for a debuggable app at VERBOSE.
        val debuggable = appContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        if (debuggable && PushDebug.logLevel == LogLevel.VERBOSE) WebView.setWebContentsDebuggingEnabled(true)
    }
}
