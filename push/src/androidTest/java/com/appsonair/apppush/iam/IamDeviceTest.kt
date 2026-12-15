package com.appsonair.apppush.iam

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.TextView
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

    private val listener = object : IamPresenterListener {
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
        val json = JSONObject().put("id", "device-$layout").put("layout", layout).put("html", html)
            .put("actions", org.json.JSONArray().put(JSONObject().put("id", "close").put("type", "CLOSE")))
        if (style != null) json.put("style", style)
        val message = IamMessageParser.parse(json).message!!
        instrumentation.runOnMainSync {
            presenter = IamPresenter(message, listener, "en").also { assertTrue(it.show(activity)) }
        }
        waitFor("displayed") { events.contains("displayed") }
        Thread.sleep(800) // the entry animation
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
}
