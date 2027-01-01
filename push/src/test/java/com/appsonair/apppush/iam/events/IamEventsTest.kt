package com.appsonair.apppush.iam.events

import com.appsonair.apppush.IInAppMessageClickListener
import com.appsonair.apppush.IInAppMessageLifecycleListener
import com.appsonair.apppush.InAppMessageActionType
import com.appsonair.apppush.InAppMessageClickEvent
import com.appsonair.apppush.InAppMessageDidDismissEvent
import com.appsonair.apppush.InAppMessageDidDisplayEvent
import com.appsonair.apppush.InAppMessageDismissReason
import com.appsonair.apppush.InAppMessageWillDismissEvent
import com.appsonair.apppush.InAppMessageWillDisplayEvent
import com.appsonair.apppush.PushError
import com.appsonair.apppush.iam.action.IamClickResult
import com.appsonair.apppush.iam.action.IamDismissReason
import com.appsonair.apppush.iam.action.IamErrorCode
import com.appsonair.apppush.iam.model.IamActionType
import com.appsonair.apppush.iam.model.IamLayout
import com.appsonair.apppush.iam.model.IamMessage
import com.appsonair.apppush.iam.model.IamStyle
import com.appsonair.apppush.iam.queue.IamDisplayState
import com.appsonair.apppush.services.PushApiService
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** A8: the event queue (S2–S5), what the app's listeners hear, and test previews (§8.3, §8.10, §8.11). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class IamEventsTest {

    @get:Rule val tmp = TemporaryFolder()

    private var now = 1_800_000_000_000L
    private val sent = mutableListOf<Pair<String, JSONObject>>()
    private val pendingAnswers = ArrayDeque<(PushApiService.Result) -> Unit>()
    private val scheduled = mutableListOf<Pair<Long, Runnable>>()
    private var subscriptionId: String? = "sub-1"
    private var currentSessionId: String? = "sess-now"
    private lateinit var dir: File

    @Before
    fun setUp() { dir = tmp.newFolder() }

    private fun queue() = IamEventQueue(
        dir = dir,
        executor = { it.run() },
        subscriptionId = { subscriptionId },
        sessionId = { currentSessionId },
        schedule = { delay, task -> scheduled += delay to task },
        clock = { now },
        send = { path, body, done -> sent += path to body; pendingAnswers += done }
    )

    private fun answer(result: PushApiService.Result) = pendingAnswers.removeFirst()(result)
    private val ok = PushApiService.Result.Success(JSONObject().put("success", true))

    private fun event(type: IamEventType = IamEventType.IMPRESSION, id: String = "m1", at: Long = now, extras: Map<String, Any> = emptyMap()) =
        IamEvent(type, id, displayId = "d-2", isFirst = false, language = "en", timestampMs = at, extras = extras)

    // MARK: - Queue

    @Test
    fun sendsOneAtATime_withTheCommonBody() {
        val q = queue()
        q.enqueue(event(extras = mapOf("renderer" to "html", "ttv_ms" to 120L)))
        q.enqueue(event(IamEventType.CLICK, extras = mapOf("action_id" to "buy")))
        assertEquals(1, sent.size)
        val (path, body) = sent[0]
        assertEquals("in-app-messages/m1/impression", path)
        assertEquals("sub-1", body.getString("subscription_id"))
        assertEquals("d-2", body.get("display_id")) // a String, not a number
        assertEquals("en", body.getString("language"))
        assertEquals("ANDROID", body.getString("platform"))
        assertEquals(now, body.getLong("occurred_at"))
        assertEquals("sess-now", body.getString("session_id"))
        // Not in the backend's body (§8.3).
        assertFalse(body.has("is_first"))
        assertFalse(body.has("timestamp"))
        assertEquals("html", body.getString("renderer"))
        answer(ok)
        assertEquals("in-app-messages/m1/click", sent[1].first)
        assertEquals("buy", sent[1].second.getString("action_id"))
        answer(ok)
        assertTrue(q.pending().isEmpty())
    }

    @Test
    fun sessionId_isTheOneTheEventHappenedIn_elseTheCurrentOne() {
        val q = queue()
        q.enqueue(event().copy(sessionId = "sess-then"))
        assertEquals("sess-then", sent[0].second.getString("session_id"))
        answer(ok)
        currentSessionId = null
        q.enqueue(event())
        assertFalse(sent[1].second.has("session_id"))
        answer(ok)
    }

    @Test
    fun sessionId_survivesARestart() {
        subscriptionId = null
        queue().enqueue(event().copy(sessionId = "sess-then"))
        subscriptionId = "sub-1"
        queue().flush()
        assertEquals("sess-then", sent.single().second.getString("session_id"))
    }

    @Test
    fun finalRefusals_drop_429Waits_5xxBacksOff() {
        val q = queue()
        q.enqueue(event(id = "a"))
        answer(PushApiService.Result.Failure("bad", retryable = false, code = 400))
        assertTrue(q.pending().isEmpty())

        q.enqueue(event(id = "b"))
        answer(PushApiService.Result.Failure("slow down", retryable = true, code = 429, retryAfterMs = 30_000))
        assertEquals(30_000L, scheduled.last().first)
        assertEquals(1, q.pending().size)
        q.flush() // foreground: try at once
        answer(PushApiService.Result.Failure("down", retryable = true, code = 503))
        assertEquals(2_000L, scheduled.last().first)
        now += 2_000; scheduled.last().second.run()
        answer(PushApiService.Result.Failure("down", retryable = true, code = 503))
        assertEquals(4_000L, scheduled.last().first)
        now += 4_000; scheduled.last().second.run()
        answer(ok)
        assertTrue(q.pending().isEmpty())
    }

    @Test
    fun noSubscriptionId_holdsUntilFlush() {
        subscriptionId = null
        val q = queue()
        q.enqueue(event())
        assertTrue(sent.isEmpty())
        subscriptionId = "sub-2"
        q.flush()
        assertEquals("sub-2", sent.single().second.getString("subscription_id"))
    }

    @Test
    fun full_dropsPageViewsFirst_andOldEventsExpire() {
        subscriptionId = null
        val q = queue()
        q.enqueue(event(IamEventType.PAGE_VIEW, id = "pv"))
        q.enqueue(event(id = "old", at = now - IamEventQueue.MAX_AGE_MS - 1))
        repeat(IamEventQueue.MAX_EVENTS) { q.enqueue(event(id = "e$it")) }
        val pending = q.pending()
        assertEquals(IamEventQueue.MAX_EVENTS, pending.size)
        assertTrue(pending.none { it.messageId == "pv" || it.messageId == "old" })
    }

    @Test
    fun survivesARestart() {
        subscriptionId = null
        queue().enqueue(event(IamEventType.DISMISS, extras = mapOf("reason" to "SWIPE")))
        subscriptionId = "sub-1"
        val reloaded = queue()
        reloaded.flush()
        assertEquals("in-app-messages/m1/dismiss", sent.single().first)
        assertEquals("SWIPE", sent.single().second.getString("reason"))
    }

    // MARK: - Public events

    private val heard = mutableListOf<String>()
    private val errors = mutableListOf<PushError>()
    private var consent = true
    private var prevent = false

    private fun publicEvents(state: IamDisplayState, q: IamEventQueue) = IamPublicEvents(
        lifecycle = { listOf(object : IInAppMessageLifecycleListener {
            override fun onWillDisplay(event: InAppMessageWillDisplayEvent) {
                heard += "will-display:${event.message.messageId}"
                if (prevent) event.preventDefault()
            }
            override fun onDidDisplay(event: InAppMessageDidDisplayEvent) { heard += "did-display" }
            override fun onWillDismiss(event: InAppMessageWillDismissEvent) { heard += "will-dismiss:${event.reason}" }
            override fun onDidDismiss(event: InAppMessageDidDismissEvent) { heard += "did-dismiss:${event.reason}" }
        }) },
        clicks = { listOf(IInAppMessageClickListener { e: InAppMessageClickEvent -> heard += "click:${e.result.actionId}:${e.result.actionType}" }) },
        state = state,
        queue = q,
        language = { "en" },
        consent = { consent },
        clock = { now },
        sessionId = { "sess-now" },
        emitError = { errors += it }
    )

    private fun message(preview: Boolean = false) =
        IamMessage("m1", IamLayout.MODAL, IamStyle(), "<p/>", emptyList(), emptyMap(), isPreview = preview)

    @Test
    fun events_carryTheMessagesOwnLanguage_notTheFiles() {
        subscriptionId = null // keep everything queued to inspect it
        val state = IamDisplayState(tmp.newFolder())
        val q = queue()
        val events = publicEvents(state, q)
        display(events, state, message().copy(language = "gu"))
        events.onClickRecorded(message().copy(language = "gu"), click())
        display(events, state, message().copy(id = "m2"))
        assertEquals(listOf("gu", "gu", "en"), q.pending().map { it.language })
    }

    private fun click(id: String = "buy") =
        IamClickResult("m1", id, IamActionType.OPEN_URL, "https://e.com", null, null, null, emptyMap(), closingMessage = true)

    private fun display(events: IamPublicEvents, state: IamDisplayState, m: IamMessage) {
        events.onWillDisplay(m)
        if (!m.isPreview) state.recordShown(m.id, now)
        events.onDisplayed(m, 42)
    }

    @Test
    fun aDisplay_reportsImpressionClickAndNoDismissForAnAction() {
        subscriptionId = null // keep everything queued to inspect it
        val state = IamDisplayState(tmp.newFolder())
        val q = queue()
        val events = publicEvents(state, q)
        val m = message()
        display(events, state, m)
        events.onClickRecorded(m, click())
        events.onClick(m, click())
        events.onClickRecorded(m, click("again"))
        events.onWillDismiss(m, IamDismissReason.ACTION)
        events.onDismissed(m, IamDismissReason.ACTION, true)

        assertEquals(listOf("will-display:m1", "did-display", "click:buy:OPEN_URL", "will-dismiss:ACTION", "did-dismiss:ACTION"), heard)
        val pending = q.pending()
        assertEquals(listOf(IamEventType.IMPRESSION, IamEventType.CLICK, IamEventType.CLICK), pending.map { it.type })
        assertTrue(pending[0].isFirst)
        assertEquals(42L, pending[0].extras["ttv_ms"])
        assertEquals("html", pending[0].extras["renderer"])
        assertTrue(pending[1].isFirst)
        assertFalse(pending[2].isFirst)
        assertEquals(1, pending.map { it.displayId }.distinct().size)
    }

    @Test
    fun displayId_isAUuid_sharedByOneDisplay_newForTheNext_andKeptOverARestart() {
        subscriptionId = null
        val state = IamDisplayState(tmp.newFolder())
        val q = queue()
        val events = publicEvents(state, q)
        repeat(2) {
            display(events, state, message())
            events.onPageView(message(), "p1")
            events.onClickRecorded(message(), click())
            events.onDismissed(message(), IamDismissReason.SWIPE, true)
        }
        val ids = q.pending().map { it.displayId }
        assertEquals(8, ids.size)
        assertEquals(1, ids.take(4).distinct().size)
        assertEquals(1, ids.drop(4).distinct().size)
        assertEquals(2, ids.distinct().size)
        ids.forEach { assertEquals(it, java.util.UUID.fromString(it).toString()) }

        subscriptionId = "sub-1"
        queue().flush()
        assertEquals(ids[0], sent.single().second.get("display_id"))
    }

    @Test
    fun dismissWithoutAction_isReported_withTheReason() {
        subscriptionId = null
        val state = IamDisplayState(tmp.newFolder())
        val q = queue()
        val events = publicEvents(state, q)
        display(events, state, message())
        events.onDismissed(message(), IamDismissReason.SWIPE, true)
        assertEquals("SWIPE", q.pending().last().extras["reason"])
        assertEquals(InAppMessageDismissReason.SWIPE.name, heard.last().substringAfter("did-dismiss:"))
    }

    @Test
    fun previewsAndNoConsent_sendNoEvents_butListenersStillHear() {
        subscriptionId = null
        val state = IamDisplayState(tmp.newFolder())
        val q = queue()
        val events = publicEvents(state, q)
        display(events, state, message(preview = true))
        events.onClickRecorded(message(preview = true), click())
        consent = false
        display(events, state, message())
        assertTrue(q.pending().isEmpty())
        assertEquals(2, heard.count { it == "did-display" })
    }

    @Test
    fun neverDisplayed_noDismissCallbacks_andErrorsAreMapped() {
        val state = IamDisplayState(tmp.newFolder())
        val events = publicEvents(state, queue())
        events.onError(message(), IamErrorCode.IAM_RENDER_TIMEOUT, "TIMEOUT")
        events.onWillDismiss(message(), IamDismissReason.SYSTEM)
        events.onDismissed(message(), IamDismissReason.SYSTEM, false)
        assertTrue(heard.isEmpty())
        assertEquals(PushError.Code.IAM_RENDER_TIMEOUT, errors.single().code)
    }

    @Test
    fun preventDefault_stopsTheDisplay_withNoDismissCallbacksOrEvents() {
        subscriptionId = null
        val q = queue()
        val events = publicEvents(IamDisplayState(tmp.newFolder()), q)
        assertTrue(events.onWillDisplay(message()))
        heard.clear()
        prevent = true
        assertFalse(events.onWillDisplay(message()))
        events.onPrevented(message())
        events.onWillDismiss(message(), IamDismissReason.SYSTEM)
        events.onDismissed(message(), IamDismissReason.SYSTEM, false)
        assertEquals(listOf("will-display:m1"), heard)
        assertTrue(q.pending().isEmpty())
    }

    @Test
    fun clickResult_mapsToThePublicTypes() {
        val r = IamClickResult("m", "c", IamActionType.CUSTOM, null, null, "p2", "upgrade", mapOf("plan" to "pro"), false).toPublic()
        assertEquals(InAppMessageActionType.CUSTOM, r.actionType)
        assertEquals("upgrade", r.customName)
        assertEquals(mapOf("plan" to "pro"), r.customData)
        assertNull(r.urlTarget)
    }

    // MARK: - Previews

    private val shown = mutableListOf<String>()
    private var foreground = true
    private val fetched = mutableListOf<String>()
    private var previewAnswer: PushApiService.Result? = null

    private fun previews() = IamPreviews(
        show = { shown += "${it.id}:${it.isPreview}" },
        isForeground = { foreground },
        runOnMain = { it.run() },
        clock = { now },
        get = { path, done -> fetched += path; previewAnswer?.let(done) }
    )

    private fun previewBody() = PushApiService.Result.Success(JSONObject().put("in_app_message",
        JSONObject().put("id", "m9").put("layout", "MODAL").put("html", "<p>hi</p>")
            .put("start_at", "2030-01-01T00:00:00Z").put("audience", JSONObject().put("type", "TEST_DEVICES"))))

    @Test
    fun preview_isConsumed_fetched_andShownAtOnce() {
        previewAnswer = previewBody()
        val p = previews()
        assertFalse(p.handlePush(mapOf("title" to "hello")))
        assertTrue(p.handlePush(mapOf(IamPreviews.PREVIEW_KEY to "pv_1")))
        assertEquals(listOf("in-app-messages/previews/pv_1"), fetched)
        assertEquals(listOf("m9:true"), shown)
        assertTrue(p.handlePush(mapOf(IamPreviews.PREVIEW_KEY to "../../etc")))
        assertEquals(1, fetched.size)
    }

    @Test
    fun preview_idInsideAdditionalData_isFound() {
        previewAnswer = previewBody()
        val p = previews()
        assertFalse(p.handlePush(mapOf("additional_data" to "{}")))
        assertFalse(p.handlePush(mapOf("additional_data" to "not json aoa_iam_preview_id")))
        assertFalse(p.handlePush(mapOf("additional_data" to """{"aoa_iam_preview_id":""}""")))
        assertTrue(p.handlePush(mapOf("additional_data" to """{"aoa_iam_preview_id":"pv_1"}""")))
        assertEquals(listOf("in-app-messages/previews/pv_1"), fetched)
        assertEquals(listOf("m9:true"), shown)
    }

    @Test
    fun preview_inTheBackground_isHeld10Minutes() {
        previewAnswer = previewBody()
        foreground = false
        val p = previews()
        p.handlePush(mapOf(IamPreviews.PREVIEW_KEY to "pv_1"))
        assertTrue(shown.isEmpty())
        now += IamPreviews.HOLD_MS
        p.onForeground()
        assertEquals(listOf("m9:true"), shown)

        p.handlePush(mapOf(IamPreviews.PREVIEW_KEY to "pv_2"))
        now += IamPreviews.HOLD_MS + 1
        p.onForeground()
        assertEquals(1, shown.size)
    }

    private fun previewItem() = JSONObject().put("id", "m9").put("layout", "MODAL").put("html", "<p>hi</p>")

    @Test
    fun preview_acceptsTheMessageItemItself() {
        previewAnswer = PushApiService.Result.Success(previewItem())
        previews().handlePush(mapOf(IamPreviews.PREVIEW_KEY to "pv_1"))
        assertEquals(listOf("m9:true"), shown)
    }

    // MARK: - N2 fallback

    private val answers = mutableMapOf<String, PushApiService.Result>()
    private var testDevice = true

    private fun fallbackPreviews() = IamPreviews(
        show = { shown += "${it.id}:${it.isPreview}" },
        isForeground = { foreground },
        runOnMain = { it.run() },
        clock = { now },
        get = { path, done -> fetched += path; answers[path]?.let(done) },
        subscriptionId = { subscriptionId },
        isTestDevice = { testDevice }
    )

    private fun pending(vararg ids: String) = PushApiService.Result.Success(JSONObject().put("previews",
        org.json.JSONArray().apply { ids.forEach { put(JSONObject().put("preview_id", it).put("expires_at", "2030-01-01T00:00:00Z")) } }))

    @Test
    fun fallback_onATestDevice_fetchesPendingPreviewsOnce() {
        answers["subscriptions/sub-1/in-app-messages/previews"] = pending("pv_1", "bad/id")
        answers["in-app-messages/previews/pv_1"] = PushApiService.Result.Success(previewItem())
        val p = fallbackPreviews()
        p.checkPending()
        assertEquals(listOf("subscriptions/sub-1/in-app-messages/previews", "in-app-messages/previews/pv_1"), fetched)
        assertEquals(listOf("m9:true"), shown)

        // The push arriving late, and the next check, do not show it again.
        p.handlePush(mapOf(IamPreviews.PREVIEW_KEY to "pv_1"))
        p.checkPending()
        assertEquals(2, fetched.size) // within 2 minutes: not asked again
        now += IamPreviews.PENDING_CHECK_INTERVAL_MS
        p.checkPending()
        assertEquals(1, shown.size)
        assertEquals(3, fetched.size)
    }

    private fun message(id: String) = PushApiService.Result.Success(previewItem().put("id", id))

    @Test
    fun fallback_showsOnlyTheNewestPendingPreview() {
        answers["subscriptions/sub-1/in-app-messages/previews"] = PushApiService.Result.Success(JSONObject().put("previews",
            org.json.JSONArray()
                .put(JSONObject().put("preview_id", "new").put("expires_at", "2030-01-01T00:09:00Z"))
                .put(JSONObject().put("preview_id", "old").put("expires_at", "2030-01-01T00:01:00Z"))))
        answers["in-app-messages/previews/new"] = message("m-new")
        answers["in-app-messages/previews/old"] = message("m-old")
        val p = fallbackPreviews()
        p.checkPending()
        p.handlePush(mapOf(IamPreviews.PREVIEW_KEY to "old"))
        assertEquals(listOf("m-new:true"), shown)
        assertEquals(2, fetched.size)
    }

    @Test
    fun aPreviewThatDownloadsLate_doesNotReplaceANewerOne() {
        val late = mutableMapOf<String, (PushApiService.Result) -> Unit>()
        val p = IamPreviews(show = { shown += it.id }, isForeground = { true }, runOnMain = { it.run() }, clock = { now },
            get = { path, done -> late[path] = done })
        p.handlePush(mapOf(IamPreviews.PREVIEW_KEY to "one"))
        p.handlePush(mapOf(IamPreviews.PREVIEW_KEY to "two"))
        late.getValue("in-app-messages/previews/two")(message("m2"))
        late.getValue("in-app-messages/previews/one")(message("m1"))
        assertEquals(listOf("m2"), shown)
    }

    @Test
    fun fallback_skipsNonTestDevicesAndUnregisteredOnes() {
        val p = fallbackPreviews()
        testDevice = false
        p.checkPending()
        testDevice = true
        subscriptionId = null
        p.checkPending()
        assertTrue(fetched.isEmpty())
    }

    @Test
    fun fallback_retriesAPreviewWhoseFetchFailed_butNotAnExpiredOne() {
        answers["subscriptions/sub-1/in-app-messages/previews"] = pending("pv_1", "pv_2")
        answers["in-app-messages/previews/pv_1"] = PushApiService.Result.Failure("offline", retryable = true)
        answers["in-app-messages/previews/pv_2"] = PushApiService.Result.Failure("gone", retryable = false, code = 404)
        val p = fallbackPreviews()
        p.checkPending()
        answers["in-app-messages/previews/pv_1"] = PushApiService.Result.Success(previewItem())
        now += IamPreviews.PENDING_CHECK_INTERVAL_MS
        p.checkPending()
        assertEquals(listOf("m9:true"), shown)
        assertEquals(2, fetched.count { it == "in-app-messages/previews/pv_1" })
        assertEquals(1, fetched.count { it == "in-app-messages/previews/pv_2" })
    }
}
