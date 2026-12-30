package com.appsonair.apppush.iam

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import com.appsonair.apppush.iam.action.IamDismissReason
import com.appsonair.apppush.iam.container.IamContainer
import com.appsonair.apppush.iam.container.IamPresenter
import com.appsonair.apppush.iam.container.IamPresenterListener
import com.appsonair.apppush.iam.model.IamMessage
import com.appsonair.apppush.iam.model.IamMessageParser
import com.appsonair.apppush.iam.render.IamHtmlDocument
import com.appsonair.apppush.iam.render.IamWebViewPool
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/** A plain screen for the message to sit on: a plain Activity, as Flutter's host is. */
class IamHostActivity : Activity() {
    var taps = 0
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(Color.WHITE)
            addView(TextView(context).apply { text = "Host app screen"; textSize = 24f; setPadding(48, 300, 48, 48) })
            setOnClickListener { taps++ }
        })
    }
}

/**
 * Shows real messages with the real presenter, WebView and touch input on a device or emulator.
 * Screenshots go to the test app's external files dir (`iam-*.png`).
 */
@RunWith(AndroidJUnit4::class)
class IamDeviceTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private lateinit var scenario: ActivityScenario<IamHostActivity>
    private lateinit var activity: IamHostActivity
    private val events = CopyOnWriteArrayList<String>()
    private var presenter: IamPresenter? = null

    @Volatile private var willDisplay: () -> Boolean = { true }
    private val listener = object : IamPresenterListener {
        override fun onWillDisplay(message: IamMessage) = willDisplay()
        override fun onPrevented(message: IamMessage) { events += "prevented" }
        override fun onDisplayed(message: IamMessage, timeToVisibleMs: Long?) { events += "displayed" }
        override fun onPageView(message: IamMessage, pageId: String) { events += "page:$pageId" }
        override fun onDismissed(message: IamMessage, reason: IamDismissReason, wasDisplayed: Boolean) {
            events += "dismissed:$reason:$wasDisplayed"
        }
        override fun onError(message: IamMessage, code: com.appsonair.apppush.iam.action.IamErrorCode, detail: String) {
            events += "error:$code:$detail"
        }
    }

    @Before
    fun setUp() {
        device.wakeUp()
        scenario = ActivityScenario.launch(IamHostActivity::class.java)
        scenario.onActivity { activity = it }
        // What IamRuntime does at initialize(): the pool creates WebViews from the app context.
        instrumentation.runOnMainSync { IamWebViewPool.init(activity) }
    }

    @After
    fun tearDown() {
        scenario.close()
    }

    private fun page(body: String, head: String = "") = """
        <!doctype html><html><head>$head<style>body{margin:0;font:16px sans-serif}
        .card{padding:24px;background:#fff;color:#111;border-radius:16px;text-align:center}</style></head>
        <body><div class="card" style="height:220px"><h2>Device test</h2><p>$body</p>
        <button data-aoa-action="close">Close</button></div>
        <script>window.addEventListener('load', function () { AppsOnAirIam.rendered(undefined, { page_id: 'p1' }); });</script>
        </body></html>
    """.trimIndent()

    private fun show(layout: String, html: String, style: JSONObject? = null) {
        start(layout, html, style)
        waitFor("displayed") { events.contains("displayed") }
        Thread.sleep(800) // the entry animation
    }

    private fun start(layout: String, html: String, style: JSONObject? = null) {
        val json = JSONObject().put("id", "device-$layout").put("layout", layout).put("html", html)
            .put("actions", org.json.JSONArray().put(JSONObject().put("id", "close").put("type", "CLOSE")))
        if (style != null) json.put("style", style)
        val message = IamMessageParser.parse(json).message!!
        instrumentation.runOnMainSync {
            presenter = IamPresenter(message, listener, "en").also { assertTrue(it.show(activity)) }
        }
    }

    /** The page never becomes visible, the app hears why, and the next message still works. */
    private fun assertNeverShown(html: String, error: String) {
        start("MODAL", html)
        waitFor(error) { events.any { it.startsWith("error:$error") } }
        assertFalse("events=$events", events.contains("displayed"))
        assertStillWorks()
    }

    private fun assertStillWorks() {
        events.clear()
        show("MODAL", page("Next message"))
        js("document.querySelector('button').click()")
        waitFor("close") { events.any { it.startsWith("dismissed") } }
    }

    private fun closeAndCheckNext() {
        js("AppsOnAirIam.click('close')")
        waitFor("close") { events.any { it.startsWith("dismissed") } }
        assertStillWorks()
    }

    private fun waitFor(what: String, timeoutMs: Long = 15_000, check: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!check()) {
            if (System.currentTimeMillis() > end) throw AssertionError("timed out waiting for $what; events=$events")
            Thread.sleep(50)
        }
    }

    private fun <T : View> find(root: View, type: Class<T>): T? {
        if (type.isInstance(root)) return type.cast(root)
        if (root is ViewGroup) for (i in 0 until root.childCount) find(root.getChildAt(i), type)?.let { return it }
        return null
    }

    private fun webView(): WebView = find(activity.window.decorView, WebView::class.java)!!

    /** The container's root: the WebView's ancestor that paints the backdrop (null for banners). */
    private fun backdropColor(): Int? {
        var v: View? = webView()
        var color: Int? = null
        instrumentation.runOnMainSync {
            while (v != null) {
                (v!!.background as? ColorDrawable)?.let { color = it.color }
                v = v!!.parent as? View
                if (v === activity.window.decorView) break
            }
        }
        return color
    }

    private fun js(script: String): String {
        val latch = CountDownLatch(1)
        var out = ""
        instrumentation.runOnMainSync { webView().evaluateJavascript(script) { out = it; latch.countDown() } }
        assertTrue("js timed out", latch.await(5, TimeUnit.SECONDS))
        return out
    }

    private fun screenshot(name: String) {
        // Shell-owned path: kept after the test app is uninstalled; pull with adb.
        device.executeShellCommand("screencap -p /data/local/tmp/iam-$name.png")
    }

    private fun tap(x: Int, y: Int) { device.executeShellCommand("input tap $x $y") }

    private fun systemFontScale() = activity.resources.configuration.fontScale

    @Test
    fun centredCustomHtml_dims50_countsPageView_andClosesOnTapOutside() {
        show("HTML", page("Centred custom HTML, no style"))
        assertTrue(events.contains("page:p1"))
        assertEquals(IamContainer.DEFAULT_DIM, backdropColor())
        assertEquals(0x80, Color.alpha(backdropColor()!!))
        // The card fits the page (about 270 CSS px here), not the 85% maximum.
        var cardHeightDp = 0f
        instrumentation.runOnMainSync { cardHeightDp = webView().height / activity.resources.displayMetrics.density }
        assertTrue("card is ${cardHeightDp}dp tall", cardHeightDp in 200f..400f)
        screenshot("centred")

        tap(device.displayWidth / 2, (device.displayHeight * 0.9).toInt())
        waitFor("backdrop dismiss") { events.any { it.startsWith("dismissed") } }
        assertEquals("dismissed:BACKDROP:true", events.last { it.startsWith("dismissed") })
    }

    /**
     * A page can finish loading before its WebView has a size (0x0): a page that fills the screen
     * then measured 0 and timed out, and text wrapped at no width gave a card far too tall.
     * It is a race, more likely in a new WebView, so show several of each.
     */
    @Test
    fun pageLoadedBeforeItHasASize_isMeasuredOnceItDoes() {
        val rendered = script("addEventListener('load', function () { AppsOnAirIam.rendered(); });")
        val fills = "<!doctype html><html><head><style>html,body{height:100%;margin:0}</style></head><body>" +
            "<div style=\"position:fixed;top:0;right:0;bottom:0;left:0;background:#fff\">Fills the screen</div>$rendered</body></html>"
        val text = raw("<div style=\"background:#fff;padding:20px\">${"Some words that wrap. ".repeat(6)}</div>$rendered")
        IamWebViewPool.lowRamCheck = { true } // a new WebView for each message
        try {
            repeat(12) { n ->
                events.clear()
                val fullScreen = n % 2 == 0
                start(if (fullScreen) "FULL_SCREEN" else "MODAL", if (fullScreen) fills else text)
                waitFor("displayed #$n") { events.any { it == "displayed" || it.startsWith("error") } }
                assertTrue("#$n events=$events", events.contains("displayed"))
                if (!fullScreen) {
                    Thread.sleep(400)
                    val page = js("document.body.getBoundingClientRect().height").toFloat()
                    var card = 0f
                    instrumentation.runOnMainSync { card = webView().height / activity.resources.displayMetrics.density }
                    assertEquals("#$n card height", page, card, 2f)
                }
                instrumentation.runOnMainSync { presenter!!.startDismiss(IamDismissReason.CLOSE_BUTTON) }
                waitFor("close") { events.any { it.startsWith("dismissed") } }
            }
        } finally {
            instrumentation.runOnMainSync { IamWebViewPool.resetForTests() }
        }
    }

    @Test
    fun prevented_neverAppears_andTheNextMessageWorks() {
        willDisplay = { false }
        assertClosedUnseen("prevented", "dismissed:SYSTEM:false")
    }

    @Test
    fun dismissedInWillDisplay_neverAppears_andTheNextMessageWorks() {
        willDisplay = { presenter!!.startDismiss(IamDismissReason.PAUSED); true }
        assertClosedUnseen("dismissed:PAUSED:false")
    }

    /** Shows a full-screen message that ends in `willDisplay`: only [expected] happens and no view is left. */
    private fun assertClosedUnseen(vararg expected: String) {
        start("FULL_SCREEN", page("Must not appear"))
        waitFor("close") { events.any { it.startsWith("dismissed") } }
        Thread.sleep(500)
        assertEquals(expected.toList(), events.toList())
        instrumentation.runOnMainSync {
            assertEquals(null, find(activity.window.decorView, WebView::class.java))
        }
        willDisplay = { true }
        assertStillWorks()
    }

    @Test
    fun banner_tapOutsideReachesTheApp_andDoesNotClose() {
        show("HTML", page("Top banner"), JSONObject().put("display_position", "TOP"))
        screenshot("banner")
        val before = activity.taps
        tap(device.displayWidth / 2, (device.displayHeight * 0.8).toInt())
        Thread.sleep(1_000)
        assertFalse(events.any { it.startsWith("dismissed") })
        assertEquals(before + 1, activity.taps)

        device.findObject(androidx.test.uiautomator.By.text("Close"))?.click()
            ?: js("document.querySelector('button').click()")
        waitFor("close") { events.any { it.startsWith("dismissed") } }
    }

    @Test
    fun fontScale_textZoomFollowsSystem_unlessThePageScalesItsOwnText() {
        val scale = systemFontScale()
        val expectedInit = (scale * 100).roundToInt() / 100.0

        show("MODAL", page("System text size, scale $scale"))
        var zoom = 0
        instrumentation.runOnMainSync { zoom = webView().settings.textZoom }
        assertEquals((scale * 100).roundToInt().coerceIn(50, 300), zoom)
        assertEquals(expectedInit, js("AppsOnAirIam.init.font_scale").toDouble(), 0.0001)
        screenshot("font-system")
        js("document.querySelector('button').click()")
        waitFor("close 1") { events.any { it.startsWith("dismissed") } }

        events.clear()
        show("MODAL", page("Page scales its own text", head = IamHtmlDocument.PAGE_FONT_SCALE_META))
        instrumentation.runOnMainSync { zoom = webView().settings.textZoom }
        assertEquals(100, zoom)
        assertEquals("the page still gets the scale", expectedInit, js("AppsOnAirIam.init.font_scale").toDouble(), 0.0001)
        screenshot("font-page")
        js("document.querySelector('button').click()")
        waitFor("close 2") { events.any { it.startsWith("dismissed") } }
        assertNotNull(presenter)
    }

    @Test
    fun fullScreen_pageGetsTheRealSafeArea_fromInitOn() {
        // Found with the example app: init and the first insets carried zeros, so a full-screen
        // page drew its buttons under the navigation bar.
        show("FULL_SCREEN", page("Full screen"))
        val init = JSONObject(js("JSON.stringify(AppsOnAirIam.init.safe_area)").trim('"').replace("\\\"", "\""))
        assertTrue("init safe area: $init", init.getInt("top") > 0 && init.getInt("bottom") > 0)
        screenshot("full")
        js("document.querySelector('button').click()")
        waitFor("close") { events.any { it.startsWith("dismissed") } }
    }

    @Test
    fun fullScreen_safeAreaIsCssVariables_matchingWhatThePageIsTold() {
        // A page pads with right: calc(var(--aoa-safe-right) + 8px) and needs no script.
        show("FULL_SCREEN", page("Full screen"))
        val sides = listOf("top", "right", "bottom", "left")
        val told = JSONObject(js("JSON.stringify(AppsOnAirIam.init.safe_area)").trim('"').replace("\\\"", "\""))
        val css = js(
            "var c = getComputedStyle(document.documentElement);" +
                "['top','right','bottom','left'].map(function (k) { return c.getPropertyValue('--aoa-safe-' + k).trim(); }).join(',')"
        ).trim('"')
        assertEquals(sides.joinToString(",") { "${told.getInt(it)}px" }, css)
        assertTrue("safe area: $told", told.getInt("top") > 0)
        js("document.querySelector('button').click()")
        waitFor("close") { events.any { it.startsWith("dismissed") } }
    }

    // ---- pages that misbehave -----------------------------------------------------------------

    private fun raw(body: String) = "<!doctype html><html><body style=\"margin:0\">$body</body></html>"

    private fun script(code: String) = "<script>$code</script>"

    @Test
    fun badPage_neverRendered_timesOut() =
        assertNeverShown(raw("<p>Forgot to call rendered()</p>"), "IAM_RENDER_TIMEOUT")

    @Test
    fun badPage_throwsBeforeRendered_timesOut() =
        assertNeverShown(raw("<p>Broken</p>" + script("missing.call(); AppsOnAirIam.rendered();")), "IAM_RENDER_TIMEOUT")

    @Test
    fun badPage_fatalErrorBeforeRendered_fails() =
        assertNeverShown(raw(script("AppsOnAirIam.error('no data', true); AppsOnAirIam.rendered(200);")), "IAM_RENDER_FAILED")

    @Test
    fun badPage_floodBeforeRendered_fails() =
        assertNeverShown(raw(script("for (var i = 0; i < 2000; i++) AppsOnAirIam.log('info', 'x'); AppsOnAirIam.rendered(200);")), "IAM_RENDER_FAILED")

    @Test
    fun badPage_renderedTwice_isShownOnce_andResizes() {
        show("MODAL", page("Rendered twice"))
        var before = 0
        instrumentation.runOnMainSync { before = webView().height }
        js("document.querySelector('.card').style.height = '360px'; AppsOnAirIam.rendered(undefined, { page_id: 'p1' });")
        waitFor("resize") { var h = 0; instrumentation.runOnMainSync { h = webView().height }; h > before }
        assertEquals("events=$events", 1, events.count { it == "displayed" })
        assertEquals("events=$events", 1, events.count { it == "page:p1" })
        closeAndCheckNext()
    }

    @Test
    fun badPage_throwsAfterRendered_staysUsable() {
        show("MODAL", page("Throws later"))
        js("setTimeout(function () { throw new Error('late'); }, 0); 1")
        Thread.sleep(500)
        assertFalse("events=$events", events.any { it.startsWith("dismissed") })
        closeAndCheckNext()
    }

    @Test
    fun badPage_navigation_isBlocked() {
        show("MODAL", page("Tries to leave"))
        val url = js("location.href")
        listOf(
            "location.href = 'https://example.com/'",
            "location.replace('https://example.com/')",
            "window.open('https://example.com/')",
            "location.href = 'intent://x#Intent;scheme=https;end'",
            "(function () { var a = document.createElement('a'); a.href = 'https://example.com/'; document.body.appendChild(a); a.click(); })()",
            "(function () { var f = document.createElement('form'); f.method = 'post'; f.action = 'https://example.com/'; document.body.appendChild(f); f.submit(); })()"
        ).forEach {
            js("$it; 1")
            Thread.sleep(400)
            assertEquals("after: $it", url, js("location.href"))
            assertEquals("after: $it", "\"object\"", js("typeof AppsOnAirIam"))
        }
        assertFalse("events=$events", events.any { it.startsWith("dismissed") })
        assertTrue("the app is still in front", activity.hasWindowFocus())
        closeAndCheckNext()
    }

    @Test
    fun badPage_reload_staysUsable() {
        show("MODAL", page("Reloads itself"))
        js("window.old = 1; location.reload(); 1")
        Thread.sleep(1_500)
        assertEquals("events=$events", 1, events.count { it == "displayed" })
        closeAndCheckNext()
    }

    @Test
    fun badPage_iframe_isNotLoaded() {
        show("MODAL", page("Embeds another site"))
        js(
            "document.addEventListener('securitypolicyviolation', function (e) { window.blocked = e.effectiveDirective + ' ' + e.blockedURI; });" +
                "var f = document.createElement('iframe'); f.src = 'https://example.com/'; document.body.appendChild(f); 1"
        )
        waitFor("the CSP to block the frame") { js("window.blocked || ''").contains("frame-src https://example.com") }
        closeAndCheckNext()
    }

    @Test
    fun badPage_floodAfterRendered_appStaysResponsive() {
        show("MODAL", page("Floods the bridge"))
        // In the background: the page's own thread is busy until its loop ends.
        js("setTimeout(function () { var t = Date.now(); for (var i = 0; i < 20000; i++) AppsOnAirIam.pageView('flood' + i); window.floodMs = Date.now() - t; }, 0); 1")
        var worstMs = 0L
        val end = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < end) {
            val asked = System.currentTimeMillis()
            instrumentation.runOnMainSync { }
            worstMs = maxOf(worstMs, System.currentTimeMillis() - asked)
            Thread.sleep(20)
        }
        val floodMs = js("window.floodMs || -1")
        android.util.Log.i("IamDeviceTest", "flood: page loop ${floodMs}ms, main thread blocked at most ${worstMs}ms")
        assertTrue("main thread blocked for ${worstMs}ms", worstMs < 2_000)
        val views = events.count { it.startsWith("page:flood") }
        assertTrue("$views of 20000 page views got through", views < 1_000) // 50 a second
        closeAndCheckNext()
    }

    @Test
    fun badPage_veryTall_isCappedAndScrolls() {
        show("MODAL", page("Very tall<div style='height:20000px'></div>").replace("height:220px", ""))
        var ratio = 0f
        instrumentation.runOnMainSync { ratio = webView().height.toFloat() / activity.window.decorView.height }
        assertTrue("card takes $ratio of the screen", ratio in 0.5f..0.86f)
        js("window.scrollTo(0, 5000); 1")
        waitFor("scroll") { js("Math.round(window.scrollY)").toInt() >= 4_000 }
        screenshot("very-tall")
        closeAndCheckNext()
    }

    /** A server that accepts the connection and never answers, so the image neither loads nor fails. */
    private fun withHangingImage(block: (img: String) -> Unit) =
        java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1")).use {
            block("<img src='https://127.0.0.1:${it.localPort}/slow.png' width='50' height='50'>")
        }

    @Test
    fun badPage_hangingImage_renderedOnLoad_timesOut() = withHangingImage { img ->
        assertNeverShown(page("Waits for a slow image $img"), "IAM_RENDER_TIMEOUT")
    }

    @Test
    fun badPage_hangingImage_renderedEarly_isShown() = withHangingImage { img ->
        show("MODAL", page("Does not wait $img").replace("window.addEventListener('load'", "document.addEventListener('DOMContentLoaded'"))
        closeAndCheckNext()
    }

    @Test
    fun darkMode_textStaysReadable_unlessThePageHandlesThemes() {
        val color = "getComputedStyle(document.querySelector('h2')).color"
        device.executeShellCommand("cmd uimode night yes")
        try {
            waitFor("dark mode") {
                scenario.onActivity { activity = it }
                activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
            }
            val body = "<div style=\"background:#fff;padding:24px\"><h2>Default text</h2><button onclick=\"AppsOnAirIam.close()\">Close</button></div>" +
                script("addEventListener('load', function () { AppsOnAirIam.rendered(); });")
            show("MODAL", raw(body))
            screenshot("dark-default")
            assertEquals("\"dark\"", js("document.documentElement.getAttribute('data-aoa-theme')"))
            assertEquals("\"rgb(0, 0, 0)\"", js(color))
            js("AppsOnAirIam.close()")
            waitFor("close") { events.any { it.startsWith("dismissed") } }
            events.clear()
            show("MODAL", "<!doctype html><html><head><style>[data-aoa-theme=dark] div{background:#111 !important}</style></head><body style=\"margin:0\">$body</body></html>")
            assertEquals("\"rgb(255, 255, 255)\"", js(color))
        } finally {
            device.executeShellCommand("cmd uimode night no")
        }
    }

    @Test
    fun keyboard_modalStaysInTheSpaceAboveIt() {
        fun form(heightPx: Int) = raw(
            "<div style=\"background:#fff;height:${heightPx}px;padding:24px;box-sizing:border-box\"><input style=\"width:100%\"></div>" +
                script("addEventListener('load', function () { AppsOnAirIam.rendered(); });")
        )
        device.executeShellCommand("settings put secure show_ime_with_hard_keyboard 1")
        try {
            for (height in listOf(220, 2000)) {
                events.clear()
                show("MODAL", form(height))
                val at = IntArray(2)
                val web = webView()
                instrumentation.runOnMainSync { web.getLocationOnScreen(at) }
                tap(at[0] + web.width / 2, at[1] + (36 * activity.resources.displayMetrics.density).roundToInt())
                fun insets() = ViewCompat.getRootWindowInsets(activity.window.decorView)!!
                waitFor("keyboard") { insets().isVisible(WindowInsetsCompat.Type.ime()) }
                Thread.sleep(800)
                screenshot("keyboard-$height")
                instrumentation.runOnMainSync { web.getLocationOnScreen(at) }
                val top = insets().getInsets(WindowInsetsCompat.Type.systemBars()).top
                val bottom = activity.window.decorView.height - insets().getInsets(WindowInsetsCompat.Type.ime()).bottom
                assertTrue("top ${at[1]} is above the safe area $top", at[1] >= top)
                assertTrue("bottom ${at[1] + web.height} is under the keyboard $bottom", at[1] + web.height <= bottom)
                assertEquals("centred", (top + bottom) / 2f, at[1] + web.height / 2f, 3f)
                js("AppsOnAirIam.close()")
                waitFor("close") { events.any { it.startsWith("dismissed") } }
                device.waitForIdle()
            }
        } finally {
            device.executeShellCommand("settings delete secure show_ime_with_hard_keyboard")
        }
    }

    @Test
    fun keyboard_backHidesItFirst_thenClosesTheMessage() {
        withKeyboardOpen(JSONObject()) {
            device.pressBack()
            waitFor("keyboard to hide") { !imeVisible() }
            Thread.sleep(500)
            assertFalse("events=$events", events.any { it.startsWith("dismissed") })

            device.pressBack()
            waitFor("back dismiss") { events.any { it.startsWith("dismissed") } }
            assertEquals("dismissed:BACK_BUTTON:true", events.last { it.startsWith("dismissed") })
        }
    }

    @Test
    fun keyboard_backHidesIt_whenTheMessageCannotBeDismissed() {
        withKeyboardOpen(JSONObject().put("dismissible", false)) {
            device.pressBack()
            waitFor("keyboard to hide") { !imeVisible() }
            device.pressBack()
            Thread.sleep(500)
            assertFalse("events=$events", events.any { it.startsWith("dismissed") })
            assertFalse("the app did not get back", activity.isFinishing)
        }
    }

    @Test
    fun back_closesTheMessage_whenTheAppTookFocus() {
        for (layout in listOf("MODAL", "FULL_SCREEN", "BANNER_TOP")) {
            events.clear()
            show(layout, page("The app moves focus"))
            hostTakesFocus()
            device.pressBack()
            waitFor("back dismiss of $layout") { events.any { it.startsWith("dismissed") } || activity.isFinishing }
            assertFalse("$layout: the app got back", activity.isFinishing)
            assertEquals("dismissed:BACK_BUTTON:true", events.last { it.startsWith("dismissed") })
        }
    }

    @Test
    fun back_isSwallowed_whenTheAppTookFocusAndTheMessageCannotBeDismissed() {
        show("MODAL", page("The app moves focus"), JSONObject().put("dismissible", false))
        hostTakesFocus()
        device.pressBack()
        Thread.sleep(500)
        assertFalse("events=$events", events.any { it.startsWith("dismissed") })
        assertFalse("the app got back", activity.isFinishing)
    }

    /** What a host does by scrolling with `fullScroll()` or opening a screen with a text field. */
    private fun hostTakesFocus() {
        instrumentation.runOnMainSync {
            val host = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
            host.isFocusableInTouchMode = true
            assertTrue("the app could not take focus", host.requestFocus())
        }
        Thread.sleep(300)
    }

    private fun imeVisible() =
        ViewCompat.getRootWindowInsets(activity.window.decorView)!!.isVisible(WindowInsetsCompat.Type.ime())

    /** Shows a modal with a text field, taps the field and runs [block] once the keyboard is up. */
    private fun withKeyboardOpen(style: JSONObject, block: () -> Unit) {
        device.executeShellCommand("settings put secure show_ime_with_hard_keyboard 1")
        try {
            show("MODAL", raw(
                "<div style=\"background:#fff;height:220px;padding:24px;box-sizing:border-box\"><input style=\"width:100%\"></div>" +
                    script("addEventListener('load', function () { AppsOnAirIam.rendered(); });")
            ), style)
            val at = IntArray(2)
            val web = webView()
            instrumentation.runOnMainSync { web.getLocationOnScreen(at) }
            tap(at[0] + web.width / 2, at[1] + (36 * activity.resources.displayMetrics.density).roundToInt())
            waitFor("keyboard") { imeVisible() }
            Thread.sleep(500)
            block()
        } finally {
            device.executeShellCommand("settings delete secure show_ime_with_hard_keyboard")
        }
    }
}
