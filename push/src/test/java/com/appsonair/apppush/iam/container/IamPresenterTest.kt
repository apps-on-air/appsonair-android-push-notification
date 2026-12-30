package com.appsonair.apppush.iam.container

import android.app.Activity
import android.net.Uri
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import com.appsonair.apppush.iam.action.IamActionEffects
import com.appsonair.apppush.iam.action.IamClickResult
import com.appsonair.apppush.iam.action.IamDismissReason
import com.appsonair.apppush.iam.action.IamErrorCode
import com.appsonair.apppush.iam.model.IamAction
import com.appsonair.apppush.iam.model.IamActionType
import com.appsonair.apppush.iam.model.IamAnimation
import com.appsonair.apppush.iam.model.IamLayout
import com.appsonair.apppush.iam.model.IamLocationPrecision
import com.appsonair.apppush.iam.model.IamMessage
import com.appsonair.apppush.iam.model.IamStyle
import com.appsonair.apppush.iam.render.IamBridgeScript
import com.appsonair.apppush.iam.render.IamWebViewPool
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/** A7: one display end to end — render, reveal, tap, close, render failure. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class IamPresenterTest {

    private val events = mutableListOf<String>()
    private var willDisplay: () -> Boolean = { true }
    private val listener = object : IamPresenterListener {
        override fun onWillDisplay(message: IamMessage) = willDisplay()
        override fun onPrevented(message: IamMessage) { events += "prevented" }
        override fun onDisplayed(message: IamMessage, timeToVisibleMs: Long?) { events += "displayed" }
        override fun onClickRecorded(message: IamMessage, result: IamClickResult) { events += "record:${result.actionId}" }
        override fun onClick(message: IamMessage, result: IamClickResult) { events += "click:${result.actionId}" }
        override fun onPageView(message: IamMessage, pageId: String) { events += "page:$pageId" }
        override fun onWillDismiss(message: IamMessage, reason: IamDismissReason) { events += "will-dismiss:$reason" }
        override fun onDismissed(message: IamMessage, reason: IamDismissReason, wasDisplayed: Boolean) { events += "dismissed:$reason:$wasDisplayed" }
        override fun onError(message: IamMessage, code: IamErrorCode, detail: String) { events += "error:$code" }
    }
    private val effects = object : IamActionEffects {
        override fun handleUrl(result: IamClickResult) = false
        override fun openInBrowser(uri: Uri): Boolean { events += "browser"; return true }
        override fun openInCustomTab(uri: Uri) = false
        override fun openInHostApp(uri: Uri) = false
        override fun requestPushPermission() {}
        override fun requestLocationPermission(precision: IamLocationPrecision) = true
    }

    private lateinit var activity: Activity

    @Before
    fun setUp() {
        activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        IamWebViewPool.resetForTests()
        IamWebViewPool.lowRamCheck = { false }
        IamWebViewPool.init(activity.application)
    }

    @After
    fun tearDown() = IamWebViewPool.resetForTests()

    private fun message(layout: IamLayout = IamLayout.MODAL) = IamMessage(
        "m1", layout, IamStyle(animation = IamAnimation.NONE), "<button data-aoa-action='go'>Go</button>", emptyList(),
        mapOf(
            "go" to IamAction("go", IamActionType.OPEN_URL, url = "https://e.com"),
            "stay" to IamAction("stay", IamActionType.CUSTOM, close = false, name = "n")
        )
    )

    private fun idle(ms: Long = 0) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun findWebView(view: View): WebView? = when (view) {
        is WebView -> view
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { findWebView(view.getChildAt(it)) }
        else -> null
    }

    private fun pageSends(type: String, payload: JSONObject = JSONObject()) {
        val web = findWebView(activity.window.decorView)!!
        val bridge = shadowOf(web).getJavascriptInterface(IamBridgeScript.NATIVE_NAME)
        val envelope = JSONObject().put("v", 1).put("id", "j").put("type", type).put("ts", 0).put("payload", payload)
        bridge.javaClass.getMethod("postMessage", String::class.java).apply { isAccessible = true }
            .invoke(bridge, envelope.toString())
        idle()
    }

    @Test
    fun rendered_revealsAndCountsTheDisplay_thenAClosingTapEndsIt() {
        val p = IamPresenter(message(), listener, "en", effects = effects)
        assertTrue(p.show(activity))
        assertEquals(IamPresenter.State.RENDERING, p.state)

        pageSends("rendered", JSONObject().put("height", 200))
        assertEquals(IamPresenter.State.SHOWN, p.state)
        assertEquals(listOf("displayed"), events)

        pageSends("action", JSONObject().put("action_id", "go"))
        idle(1_000)
        assertEquals(
            listOf("displayed", "record:go", "click:go", "will-dismiss:ACTION", "dismissed:ACTION:true", "browser"),
            events
        )
        assertEquals(IamPresenter.State.ENDED, p.state)
        assertEquals(null, findWebView(activity.window.decorView))
    }

    @Test
    fun tapsBeforeRendered_areIgnored() {
        val p = IamPresenter(message(), listener, "en", effects = effects)
        p.show(activity)
        pageSends("action", JSONObject().put("action_id", "go"))
        assertTrue(events.isEmpty())
        assertEquals(IamPresenter.State.RENDERING, p.state)
    }

    @Test
    fun closeButton_closesWithCloseButtonReason() {
        val p = IamPresenter(message(IamLayout.BANNER_TOP), listener, "en", effects = effects)
        p.show(activity)
        pageSends("rendered", JSONObject().put("height", 90))
        pageSends("action", JSONObject().put("action_id", "stay"))
        pageSends("close")
        idle(1_000)
        assertEquals(
            listOf("displayed", "record:stay", "click:stay", "will-dismiss:CLOSE_BUTTON", "dismissed:CLOSE_BUTTON:true"),
            events
        )
    }

    @Test
    fun noRenderedIn5s_isATimeout_withNoImpression() {
        val p = IamPresenter(message(), listener, "en", effects = effects)
        p.show(activity)
        idle(5_100)
        assertEquals(listOf("error:IAM_RENDER_TIMEOUT", "will-dismiss:SYSTEM", "dismissed:SYSTEM:false"), events)
        assertEquals(IamPresenter.State.ENDED, p.state)
        assertEquals(null, findWebView(activity.window.decorView))
    }

    @Test
    fun rendered_countsTheFirstPageView_andEachPageOnce() {
        val p = IamPresenter(message(), listener, "en", effects = effects)
        p.show(activity)
        pageSends("rendered", JSONObject().put("height", 200).put("page_id", "p1"))
        pageSends("page_view", JSONObject().put("page_id", "p1"))
        pageSends("page_view", JSONObject().put("page_id", "p2"))
        pageSends("page_view", JSONObject().put("page_id", "p2"))
        assertEquals(listOf("displayed", "page:p1", "page:p2"), events)
    }

    @Test
    fun prevented_isNeverShownOrCounted() {
        willDisplay = { false }
        val p = IamPresenter(message(), listener, "en", effects = effects)
        p.show(activity)
        pageSends("rendered", JSONObject().put("height", 200).put("page_id", "p1"))
        idle(1_000)
        assertEquals(listOf("prevented", "will-dismiss:SYSTEM", "dismissed:SYSTEM:false"), events)
        assertEquals(IamPresenter.State.ENDED, p.state)
        assertEquals(null, findWebView(activity.window.decorView))
    }

    @Test
    fun dismissedDuringWillDisplay_isNotCounted_evenWhenAlsoPrevented() {
        for (proceed in listOf(true, false)) {
            events.clear()
            lateinit var p: IamPresenter
            willDisplay = { p.startDismiss(IamDismissReason.PAUSED); proceed }
            p = IamPresenter(message(), listener, "en", effects = effects)
            p.show(activity)
            pageSends("rendered", JSONObject().put("height", 200).put("page_id", "p1"))
            idle(1_000)
            assertEquals(listOf("will-dismiss:PAUSED", "dismissed:PAUSED:false"), events)
            assertEquals(IamPresenter.State.ENDED, p.state)
        }
    }

    @Test
    fun closing_tellsThePageItIsNoLongerVisible() {
        val p = IamPresenter(message(), listener, "en", effects = effects)
        p.show(activity)
        pageSends("rendered", JSONObject().put("height", 200))
        val web = findWebView(activity.window.decorView)!!
        pageSends("close")
        val js = shadowOf(web).lastEvaluatedJavascript
        assertTrue(js, js.contains("visibility") && js.contains("false"))
    }
}
