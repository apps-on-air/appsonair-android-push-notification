package com.appsonair.apppush.iam.render

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A6: the `rendered` gate, timeout, failures and what the page may do after (§5.3, §8.6). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class IamRenderSessionTest {

    private val events = mutableListOf<String>()
    private val listener = object : IamRenderListener {
        override fun onRendered(message: BridgeMessage.Rendered) { events += "rendered:${message.height}" }
        override fun onResize(height: Int) { events += "resize:$height" }
        override fun onAction(actionId: String, pageId: String?, inputs: Map<String, String>) { events += "action:$actionId" }
        override fun onPageView(pageId: String) { events += "page:$pageId" }
        override fun onCloseRequested() { events += "close" }
        override fun onRenderFailed(failure: RenderFailure, detail: String) { events += "failed:$failure" }
    }

    private var now = 0L
    private val timers = mutableListOf<Pair<Long, Runnable>>()
    private val cancelled = mutableSetOf<Runnable>()
    private lateinit var session: IamRenderSession

    private fun fireTimers() = timers.filter { it.second !in cancelled }.forEach { it.second.run() }

    private fun msg(type: String, payload: JSONObject = JSONObject()) =
        JSONObject().put("v", 1).put("id", "j").put("type", type).put("ts", 0).put("payload", payload).toString()

    private fun rendered(h: Int = 300, page: String? = "p1") =
        msg("rendered", JSONObject().put("height", h).apply { if (page != null) put("page_id", page) })

    @Before
    fun setUp() {
        session = IamRenderSession(listener, { delay, task -> timers += delay to task; Cancellable { cancelled += task } }, { now })
        session.start()
    }

    @Test
    fun rendered_passesTheGate_andCancelsTheTimeout() {
        session.onPageMessage(rendered())
        fireTimers()

        assertEquals(listOf("rendered:300"), events)
        assertEquals(IamRenderSession.State.SHOWN, session.state)
        assertEquals(5_000L, timers.single().first)
    }

    @Test
    fun noRenderedIn5s_isATimeout() {
        fireTimers()
        session.onPageMessage(rendered())

        assertEquals(listOf("failed:TIMEOUT"), events)
    }

    @Test
    fun fatalErrorBeforeRendered_failsTheRender_nonFatalDoesNot() {
        session.onPageMessage(msg("error", JSONObject().put("message", "img").put("fatal", false)))
        assertTrue(events.isEmpty())
        session.onPageMessage(msg("error", JSONObject().put("message", "boom").put("fatal", true)))
        assertEquals(listOf("failed:FATAL_ERROR"), events)
    }

    @Test
    fun moreThanThreeRejectedBeforeRendered_failsTheRender() {
        repeat(3) { session.onPageMessage("garbage") }
        assertTrue(events.isEmpty())
        session.onPageMessage(msg("navigate"))
        assertEquals(listOf("failed:TOO_MANY_REJECTED"), events)
    }

    @Test
    fun rejectedAfterRendered_areJustDropped() {
        session.onPageMessage(rendered())
        repeat(10) { session.onPageMessage("garbage") }
        assertEquals(listOf("rendered:300"), events)
    }

    @Test
    fun actionsBeforeRendered_areIgnored() {
        session.onPageMessage(msg("action", JSONObject().put("action_id", "shop")))
        session.onPageMessage(msg("close"))
        assertTrue(events.isEmpty())
        assertEquals(IamRenderSession.State.LOADING, session.state)
    }

    @Test
    fun afterRendered_everyMessageIsForwarded() {
        session.onPageMessage(rendered())
        session.onPageMessage(msg("resize", JSONObject().put("height", 420)))
        session.onPageMessage(msg("action", JSONObject().put("action_id", "shop")))
        session.onPageMessage(msg("close"))

        assertEquals(listOf("rendered:300", "resize:420", "action:shop", "close"), events)
    }

    @Test
    fun secondRendered_isAResize() {
        session.onPageMessage(rendered(300))
        session.onPageMessage(rendered(500))
        assertEquals(listOf("rendered:300", "resize:500"), events)
    }

    @Test
    fun pageViews_onceEach_firstPageCountedWithRendered() {
        session.onPageMessage(rendered(page = "p1"))
        session.onPageMessage(msg("page_view", JSONObject().put("page_id", "p1")))
        session.onPageMessage(msg("page_view", JSONObject().put("page_id", "p2")))
        session.onPageMessage(msg("page_view", JSONObject().put("page_id", "p2")))

        assertEquals(listOf("rendered:300", "page:p2"), events)
    }

    @Test
    fun afterEnd_thePageIsIgnored() {
        session.onPageMessage(rendered())
        session.end()
        session.onPageMessage(msg("action", JSONObject().put("action_id", "shop")))
        session.fail(RenderFailure.PROCESS_GONE, "late")

        assertEquals(listOf("rendered:300"), events)
    }

    @Test
    fun flood_isRateLimited() {
        session.onPageMessage(rendered())
        repeat(100) { session.onPageMessage(msg("resize", JSONObject().put("height", 10 + it))) }
        // rendered used one slot of the 50 this second.
        assertEquals(50, events.size)
    }

    @Test
    fun failure_isReportedOnce() {
        session.fail(RenderFailure.LOAD_ERROR, "x")
        session.fail(RenderFailure.PROCESS_GONE, "y")
        fireTimers()
        assertEquals(listOf("failed:LOAD_ERROR"), events)
    }
}
