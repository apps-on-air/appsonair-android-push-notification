package com.appsonair.apppush.iam.render

import android.content.ComponentCallbacks2
import android.content.Context
import android.net.Uri
import android.os.Looper
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/** A6: the WebView setup (§8.7), the pool policy (§8.6) and one render end to end. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class IamWebViewTest {

    private lateinit var context: Context
    private val events = mutableListOf<String>()
    private val listener = object : IamRenderListener {
        override fun onRendered(message: BridgeMessage.Rendered) { events += "rendered:${message.height}" }
        override fun onResize(height: Int) { events += "resize:$height" }
        override fun onAction(actionId: String, pageId: String?, inputs: Map<String, String>) { events += "action:$actionId" }
        override fun onPageView(pageId: String) { events += "page:$pageId" }
        override fun onCloseRequested() { events += "close" }
        override fun onRenderFailed(failure: RenderFailure, detail: String) { events += "failed:$failure" }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        IamWebViewPool.resetForTests()
        IamWebViewPool.lowRamCheck = { false }
        IamWebViewPool.init(context)
    }

    @After
    fun tearDown() = IamWebViewPool.resetForTests()

    private fun request(url: String, mainFrame: Boolean = true) = object : WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(url)
        override fun isForMainFrame() = mainFrame
        override fun isRedirect() = false
        override fun hasGesture() = true
        override fun getMethod() = "GET"
        override fun getRequestHeaders() = emptyMap<String, String>()
    }

    private fun session() = IamRenderSession(listener, { _, _ -> Cancellable {} }, { 0L })

    /** What the page would send through AppsOnAirIamNative.postMessage. */
    private fun pageSends(view: WebView, type: String, payload: JSONObject) {
        val bridge = shadowOf(view).getJavascriptInterface(IamBridgeScript.NATIVE_NAME)
        val envelope = JSONObject().put("v", 1).put("id", "j").put("type", type).put("ts", 0).put("payload", payload)
        bridge.javaClass.getMethod("postMessage", String::class.java).apply { isAccessible = true }
            .invoke(bridge, envelope.toString())
        shadowOf(Looper.getMainLooper()).idle()
    }

    // MARK: - Configuration

    @Test
    fun settings_failClosed() {
        val web = IamWebView.create(context)!!
        val s = web.view.settings

        assertTrue(s.javaScriptEnabled)
        assertFalse(s.domStorageEnabled)
        assertFalse(s.allowFileAccess)
        assertFalse(s.allowContentAccess)
        assertFalse(s.javaScriptCanOpenWindowsAutomatically)
        assertEquals(WebSettings.MIXED_CONTENT_NEVER_ALLOW, s.mixedContentMode)
        assertTrue(s.mediaPlaybackRequiresUserGesture)
        assertNotNull(shadowOf(web.view).getJavascriptInterface(IamBridgeScript.NATIVE_NAME))
        web.destroy()
    }

    @Test
    fun load_servesOnlyTheCurrentDocument_onAnHttpsOrigin() {
        val web = IamWebView.create(context)!!
        web.load("<html>doc</html>", session(), textScale = 1.3f)

        val url = shadowOf(web.view).lastLoadedUrl
        assertEquals("https://appassets.androidplatform.net/iam/1/index.html", url)
        assertEquals(130, web.view.settings.textZoom)

        val client = shadowOf(web.view).webViewClient
        val served = client.shouldInterceptRequest(web.view, request(url))!!
        assertEquals(200, served.statusCode)
        assertEquals("<html>doc</html>", served.data.readBytes().decodeToString())
        assertEquals(404, client.shouldInterceptRequest(web.view, request("https://appassets.androidplatform.net/iam/0/index.html"))!!.statusCode)
        assertEquals(404, client.shouldInterceptRequest(web.view, request("https://appassets.androidplatform.net/iam/1/secret"))!!.statusCode)
        // Images from the real web are not ours to serve: the network loads them.
        assertNull(client.shouldInterceptRequest(web.view, request("https://cdn.example.com/a.png", mainFrame = false)))
        web.destroy()
    }

    @Test
    fun everyNavigation_isBlocked() {
        val web = IamWebView.create(context)!!
        val client = shadowOf(web.view).webViewClient
        assertTrue(client.shouldOverrideUrlLoading(web.view, request("https://evil.example.com")))
        assertTrue(client.shouldOverrideUrlLoading(web.view, request("intent://x#Intent;end")))
        web.destroy()
    }

    @Test
    fun mainDocumentLoadError_failsTheRender() {
        val web = IamWebView.create(context)!!
        val s = session()
        web.load("<html></html>", s, 1f)
        shadowOf(web.view).webViewClient.onReceivedHttpError(
            web.view, request("https://appassets.androidplatform.net/iam/1/index.html"),
            android.webkit.WebResourceResponse("text/html", "utf-8", 500, "x", emptyMap(), null)
        )
        assertEquals(listOf("failed:LOAD_ERROR"), events)
        web.destroy()
    }

    @Test
    fun rendererGone_isReported_andDoesNotCrashTheApp() {
        val web = IamWebView.create(context)!!
        web.load("<html></html>", session(), 1f)
        var gone = false
        web.onProcessGone = { gone = true }

        val handled = shadowOf(web.view).webViewClient.onRenderProcessGone(web.view, object : RenderProcessGoneDetail() {
            override fun didCrash() = true
            override fun rendererPriorityAtExit() = 0
        })

        assertTrue(handled)
        assertTrue(gone)
        assertTrue(web.isDestroyed)
        assertEquals(listOf("failed:PROCESS_GONE"), events)
    }

    @Test
    fun pageMessages_reachTheSessionOnMain() {
        val web = IamWebView.create(context)!!
        web.load("<html></html>", session(), 1f)

        pageSends(web.view, "rendered", JSONObject().put("height", 200))
        pageSends(web.view, "action", JSONObject().put("action_id", "shop"))

        assertEquals(listOf("rendered:200", "action:shop"), events)
        web.destroy()
    }

    // MARK: - Pool

    @Test
    fun pool_keepsTheWebViewForTheNextMessage_evenWithNothingQueued() {
        // A new WebView costs a renderer start: the next message reuses this one.
        val first = IamWebViewPool.acquire()!!
        IamWebViewPool.release(first, moreQueued = false)
        assertFalse(first.isDestroyed)
        assertSame(first, IamWebViewPool.acquire())
    }

    @Test
    fun pool_onLowRam_keepsTheWebViewOnlyWhenMoreAreQueued() {
        IamWebViewPool.lowRamCheck = { true }
        val first = IamWebViewPool.acquire()!!
        IamWebViewPool.release(first, moreQueued = true)
        assertSame(first, IamWebViewPool.acquire())

        IamWebViewPool.release(first, moreQueued = false)
        assertTrue(first.isDestroyed)
        assertNotSame(first, IamWebViewPool.acquire())
    }

    @Test
    fun pool_destroysTheIdleWebViewAfter5Minutes() {
        val web = IamWebViewPool.acquire()!!
        IamWebViewPool.release(web, moreQueued = true)

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(IamWebViewPool.IDLE_TIMEOUT_MS))

        assertTrue(web.isDestroyed)
    }

    @Test
    fun pool_destroysTheIdleWebViewOnMemoryPressureAndBackground() {
        val web = IamWebViewPool.acquire()!!
        IamWebViewPool.release(web, moreQueued = true)

        @Suppress("DEPRECATION")
        IamWebViewPool.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(web.isDestroyed)
    }

    @Test
    fun warmUp_createsOneWhenMainIsIdle_butNotOnLowRam() {
        val idleTasks = mutableListOf<Runnable>()
        IamWebViewPool.whenMainIdle = { idleTasks += it }
        IamWebViewPool.lowRamCheck = { true }
        var created = 0
        IamWebViewPool.factory = { created++; IamWebView.create(it) }
        IamWebViewPool.warmUp()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, created)

        IamWebViewPool.lowRamCheck = { false }
        IamWebViewPool.warmUp()
        IamWebViewPool.warmUp()
        assertEquals("one warm-up waits for idle, not two", 1, idleTasks.size)
        assertEquals("nothing is created before main is idle", 0, created)
        idleTasks.forEach { it.run() }
        assertEquals(1, created)
        // The warm one is what the next message gets.
        IamWebViewPool.acquire()
        assertEquals(1, created)
    }

    @Test
    fun noWebView_turnsRenderingOffForTheProcess() {
        IamWebViewPool.factory = { null }

        val renderer = IamHtmlRenderer(listener)
        assertNull(renderer.render("<p>x</p>", IamRenderEnvironment(400, 800), "en", "MODAL"))

        assertEquals(listOf("failed:WEBVIEW_UNAVAILABLE"), events)
        assertTrue(IamWebViewPool.isUnavailable)
    }

    // MARK: - Renderer end to end

    @Test
    fun renderer_loadsThePreparedDocument_andReportsRendered() {
        val renderer = IamHtmlRenderer(listener)
        val web = renderer.render("<div data-aoa-action=\"shop\">Buy</div>", IamRenderEnvironment(400, 800, theme = "dark"), "es", "MODAL")!!

        val url = shadowOf(web.view).lastLoadedUrl
        val doc = shadowOf(web.view).webViewClient.shouldInterceptRequest(web.view, request(url))!!.data.readBytes().decodeToString()
        assertTrue(doc.contains(IamHtmlDocument.CSP))
        assertTrue(doc.contains("data-aoa-theme=\"dark\""))
        assertTrue(doc.contains("\"language\":\"es\""))

        pageSends(web.view, "rendered", JSONObject().put("height", 250))
        assertEquals(listOf("rendered:250"), events)
        assertNotNull(renderer.timeToVisibleMs)

        renderer.dismiss(moreQueued = false)
        assertFalse("kept for the next message", web.isDestroyed)
        assertSame(web, IamWebViewPool.acquire())
    }

    @Test
    fun renderer_textZoom_followsSystem_unlessThePageScalesItsOwnText() {
        // Open decision 5: font_scale is always sent; textZoom applies it only without the opt-out.
        val env = IamRenderEnvironment(400, 800, fontScale = 1.3f)
        val plain = IamHtmlRenderer(listener).render("<p>x</p>", env, "en", "MODAL")!!
        assertEquals(130, plain.view.settings.textZoom)

        val html = "<html><head>${IamHtmlDocument.PAGE_FONT_SCALE_META}</head><body>x</body></html>"
        val own = IamHtmlRenderer(listener).render(html, env, "en", "MODAL")!!
        assertEquals(100, own.view.settings.textZoom)
        val url = shadowOf(own.view).lastLoadedUrl
        val doc = shadowOf(own.view).webViewClient.shouldInterceptRequest(own.view, request(url))!!.data.readBytes().decodeToString()
        assertTrue("the page still gets the scale", doc.contains("\"font_scale\":1.3"))
    }

    @Test
    fun renderer_timeout_destroysTheWebViewUnseen() {
        val timers = mutableListOf<Runnable>()
        val renderer = IamHtmlRenderer(listener, schedule = { _, task -> timers += task; Cancellable {} })
        val web = renderer.render("<p>x</p>", IamRenderEnvironment(400, 800), "en", "MODAL")!!

        timers.forEach { it.run() }

        assertEquals(listOf("failed:TIMEOUT"), events)
        assertTrue(web.isDestroyed)
    }
}
