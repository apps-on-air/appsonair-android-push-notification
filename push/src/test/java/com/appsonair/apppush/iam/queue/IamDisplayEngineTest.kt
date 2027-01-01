package com.appsonair.apppush.iam.queue

import android.app.Activity
import com.appsonair.apppush.iam.CachedCdnFile
import com.appsonair.apppush.iam.CdnFileMeta
import com.appsonair.apppush.iam.IamSnapshot
import com.appsonair.apppush.iam.IamSubscriptionConfig
import com.appsonair.apppush.iam.action.IamDismissReason
import com.appsonair.apppush.iam.container.IamPresenterListener
import com.appsonair.apppush.iam.model.IamAudience
import com.appsonair.apppush.iam.model.IamAudienceType
import com.appsonair.apppush.iam.model.IamDelivery
import com.appsonair.apppush.iam.model.IamLayout
import com.appsonair.apppush.iam.model.IamMessage
import com.appsonair.apppush.iam.model.IamRedisplay
import com.appsonair.apppush.iam.model.IamRedisplayMode
import com.appsonair.apppush.iam.model.IamStyle
import com.appsonair.apppush.iam.model.IamTriggerCondition
import com.appsonair.apppush.iam.model.IamTriggerKind
import com.appsonair.apppush.iam.model.IamTriggerOperator
import com.appsonair.apppush.iam.render.Cancellable
import com.appsonair.apppush.iam.trigger.IamTriggerStore
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A5: when messages show — triggers, timers, schedule, queue order and gaps (§4.4, §8.5). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class IamDisplayEngineTest {

    @get:Rule val tmp = TemporaryFolder()

    private var now = 1_000_000L
    private val wallBase = 1_800_000_000_000L
    private class Task(val at: Long, val run: Runnable) { var cancelled = false }
    private val tasks = mutableListOf<Task>()

    private fun advance(ms: Long) {
        val end = now + ms
        while (true) {
            val next = tasks.filter { !it.cancelled && it.at <= end }.minByOrNull { it.at } ?: break
            tasks.remove(next)
            now = maxOf(now, next.at)
            next.run.run()
        }
        now = end
    }

    private val log = mutableListOf<String>()
    private val displays = mutableMapOf<String, FakeDisplay>()
    private var activity: Activity? = null
    private var showSucceeds = true

    private inner class FakeDisplay(val message: IamMessage, val listener: IamPresenterListener) : IamDisplay {
        override fun show(activity: Activity): Boolean {
            log += "show:${message.id}"
            if (!showSucceeds) { listener.onDismissed(message, IamDismissReason.SYSTEM, false); return false }
            return true
        }
        fun rendered() = listener.onDisplayed(message, 10)
        fun prevented() {
            listener.onPrevented(message)
            listener.onDismissed(message, IamDismissReason.SYSTEM, false)
        }
        override fun dismiss(reason: IamDismissReason) {
            log += "dismiss:${message.id}:$reason"
            listener.onDismissed(message, reason, true)
        }
    }

    private lateinit var triggers: IamTriggerStore
    private lateinit var state: IamDisplayState
    private lateinit var engine: IamDisplayEngine
    private var startCheckDecision: IamStartCheck.Decision? = IamStartCheck.Decision.SHOW
    private var refreshRequested = 0
    private var pendingCheck: ((IamStartCheck.Decision) -> Unit)? = null
    private val hourOld get() = snapshot(fetchedAt = wallBase + now - 3_600_000)

    @Before
    fun setUp() {
        activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        triggers = IamTriggerStore()
        state = IamDisplayState(tmp.newFolder())
        engine = IamDisplayEngine(
            triggers = triggers,
            state = state,
            eligibility = IamDeviceEligibility(state, consent = { true }),
            displayFactory = { m, l, _ -> FakeDisplay(m, l).also { displays[m.id] = it } },
            resumedActivity = { activity },
            schedule = { delay, task -> Task(now + delay, task).also { tasks += it }.let { t -> Cancellable { t.cancelled = true } } },
            uptime = { now },
            wallClock = { wallBase + now },
            startCheck = { _, done -> startCheckDecision?.let(done) ?: run { pendingCheck = done } },
            requestMessagesRefresh = { refreshRequested++ },
            jitterMs = { 1_000 }
        )
        triggers.addListener { engine.onTriggersChanged(it) }
    }

    private fun msg(
        id: String,
        triggers: List<List<IamTriggerCondition>> = emptyList(),
        priority: Int = 0,
        redisplay: IamRedisplay = IamRedisplay(),
        startAt: Long? = null,
        endAt: Long? = null,
        audience: IamAudience = IamAudience(),
        platforms: Set<String> = emptySet()
    ) = IamMessage(
        id, IamLayout.MODAL, IamStyle(), "<p/>", emptyList(), emptyMap(),
        delivery = IamDelivery(platforms = platforms, audience = audience, triggers = triggers, redisplay = redisplay,
            priority = priority, startAtMs = startAt, endAtMs = endAt)
    )

    private fun custom(key: String, value: Any) = listOf(listOf(IamTriggerCondition(IamTriggerKind.CUSTOM, IamTriggerOperator.EQUAL, key, value)))

    private fun snapshot(enabled: Boolean = true, fetchedAt: Long = wallBase + now, config: IamSubscriptionConfig? = null): IamSnapshot {
        val meta = CdnFileMeta("cdn.example", "e1", null, "x", fetchedAt)
        val file = CachedCdnFile(ByteArray(0), JSONObject(), meta)
        return IamSnapshot(config ?: IamSubscriptionConfig(isIAMEnabled = enabled), file, file, "en")
    }

    private fun load(vararg messages: IamMessage, snap: IamSnapshot = snapshot()) = engine.onSnapshot(snap, messages.toList())

    private fun showAndClose(id: String) {
        displays.getValue(id).rendered()
        displays.getValue(id).dismiss(IamDismissReason.CLOSE_BUTTON)
    }

    @Test
    fun appOpen_showsOncePerAppLaunch_inPriorityOrder_withA500msGap() {
        engine.onSessionStarted()
        load(msg("second", priority = 9, redisplay = IamRedisplay(IamRedisplayMode.EVERY_TIME)), msg("first", priority = 1))
        assertEquals(listOf("show:first"), log)
        showAndClose("first")
        advance(499)
        assertEquals(listOf("show:first", "dismiss:first:CLOSE_BUTTON"), log)
        advance(1)
        assertEquals("show:second", log.last())
        showAndClose("second")
        advance(10_000)
        engine.onForeground() // no new Session: nothing again
        assertEquals(4, log.size)

        engine.onBackground()
        engine.onSessionStarted() // new Session in the same process: not a new app open
        advance(10_000)
        assertEquals(4, log.size)
        // Published since: this one has not been seen yet.
        load(msg("second", priority = 9, redisplay = IamRedisplay(IamRedisplayMode.EVERY_TIME)), msg("new"))
        assertEquals("show:new", log.last())
    }

    @Test
    fun queue_lowestPriorityNumberFirst_zeroOnTop() {
        engine.paused = true
        engine.onSessionStarted()
        load(msg("p10", priority = 10), msg("p2", priority = 2), msg("zeroB", priority = 0), msg("unsetA"),
            msg("p1b", priority = 1), msg("p1a", priority = 1), msg("max", priority = 1000))
        assertEquals(listOf("unsetA", "zeroB", "p1a", "p1b", "p2", "p10", "max"), engine.queuedIds)
    }

    @Test
    fun warmUp_followsTheIamSwitch_notEligibility() {
        var warmUps = 0
        fun build() = IamDisplayEngine(
            triggers = triggers,
            state = state,
            eligibility = IamDeviceEligibility(state, consent = { true }),
            displayFactory = { m, l, _ -> FakeDisplay(m, l).also { displays[m.id] = it } },
            resumedActivity = { activity },
            schedule = { delay, task -> Task(now + delay, task).also { tasks += it }.let { t -> Cancellable { t.cancelled = true } } },
            uptime = { now },
            wallClock = { wallBase + now },
            warmUp = { warmUps++ }
        )

        // IAM on with nothing eligible: still warm, so a test preview or a later message is fast.
        engine = build()
        engine.onSessionStarted()
        load()
        assertEquals(1, warmUps)
        load(msg("a"))
        assertEquals("show:a", log.last())
        assertEquals("not while a message shows", 1, warmUps)

        // IAM off: never.
        warmUps = 0
        engine = build()
        engine.onSessionStarted()
        load(msg("t", triggers = custom("k", 1)), snap = snapshot(enabled = false))
        assertEquals(0, warmUps)
    }

    @Test
    fun nothingShows_whenIamIsOff_filesAreStale_orAudienceNeedsSegments() {
        engine.onSessionStarted()
        load(msg("a"), snap = snapshot(enabled = false))
        load(msg("a"), snap = snapshot(fetchedAt = wallBase + now - IamSnapshot.STALE_LIMIT_MS - 1))
        load(msg("seg", audience = IamAudience(IamAudienceType.SEGMENT, listOf("s1"))), msg("ios", platforms = setOf("IOS")))
        assertTrue(log.isEmpty())
    }

    @Test
    fun testDevicesAndSpecificPeople_useTheSubscriptionConfig() {
        engine.onSessionStarted()
        val config = IamSubscriptionConfig(isIAMEnabled = true, isTestDevice = true, specificPeopleMessageIds = setOf("sp"))
        load(
            msg("td", audience = IamAudience(IamAudienceType.TEST_DEVICES)),
            msg("sp", audience = IamAudience(IamAudienceType.SPECIFIC_PEOPLE)),
            msg("other", audience = IamAudience(IamAudienceType.SPECIFIC_PEOPLE)),
            snap = snapshot(config = config)
        )
        assertEquals(listOf("show:sp"), log) // ids order: sp before td
        showAndClose("sp"); advance(500)
        assertEquals("show:td", log.last())
        showAndClose("td"); advance(500)
        assertEquals(1, log.count { it == "show:td" } )
        assertTrue(log.none { it.contains("other") })
    }

    @Test
    fun customTrigger_showsWhenSet_andAgainOnlyWhenReTriggered() {
        engine.onSessionStarted()
        load(msg("t", triggers = custom("screen", "cart"), redisplay = IamRedisplay(IamRedisplayMode.EVERY_TIME)))
        assertTrue(log.isEmpty())
        triggers.add("screen", "cart")
        assertEquals(listOf("show:t"), log)
        showAndClose("t"); advance(1_000)
        engine.onForeground(); triggers.add("other", 1)
        assertEquals(1, log.count { it == "show:t" })
        triggers.add("screen", "home"); triggers.add("screen", "cart")
        assertEquals(2, log.count { it == "show:t" })
    }

    @Test
    fun sessionTime_firesOnTime_andPausesInTheBackground() {
        engine.onSessionStarted()
        val t = listOf(listOf(IamTriggerCondition(IamTriggerKind.SESSION_TIME, IamTriggerOperator.GREATER_OR_EQUAL, null, 30.0)))
        load(msg("s", triggers = t))
        advance(20_000)
        engine.onBackground()
        advance(60_000)
        assertTrue(log.isEmpty())
        engine.onForeground()
        advance(9_000)
        assertTrue(log.isEmpty())
        advance(1_000)
        assertEquals(listOf("show:s"), log)
    }

    @Test
    fun paused_dismissesWithPaused_andHoldsTheQueue() {
        engine.onSessionStarted()
        load(msg("a"), msg("b", priority = 2))
        engine.paused = true
        assertEquals(listOf("show:a", "dismiss:a:PAUSED"), log)
        advance(5_000)
        assertEquals(2, log.size)
        engine.paused = false
        assertEquals("show:b", log.last())
    }

    @Test
    fun userLeft_closesTheirMessage_dropsTheirQueuedOne_andTheNextOneShows() {
        fun forThem(id: String, priority: Int) = msg(id, priority = priority, audience = IamAudience(IamAudienceType.SPECIFIC_PEOPLE))
        val people = snapshot().let { it.copy(config = it.config.copy(specificPeopleMessageIds = setOf("theirs", "theirs2"))) }
        load(forThem("theirs", 0), forThem("theirs2", 1), msg("all", priority = 2), snap = people)
        engine.onSessionStarted()
        displays.getValue("theirs").rendered()
        engine.onUserLeft()
        advance(5_000)
        assertEquals(listOf("show:theirs", "dismiss:theirs:SYSTEM", "show:all"), log)
        // A test preview belongs to the device.
        engine.showPreview(msg("p"))
        advance(1_000)
        engine.onUserLeft()
        assertEquals("p", engine.showingId)
    }

    @Test
    fun noActivity_waitsForOneToResume() {
        activity = null
        engine.onSessionStarted()
        load(msg("a"))
        assertTrue(log.isEmpty())
        activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        engine.onActivityResumed()
        assertEquals(listOf("show:a"), log)
    }

    @Test
    fun renderFailure_requeuesOnce_thenSkipsForTheSession() {
        showSucceeds = false
        engine.onSessionStarted()
        load(msg("a"))
        advance(500)
        advance(500)
        assertEquals(listOf("show:a", "show:a"), log)
        assertTrue(engine.queuedIds.isEmpty())
    }

    @Test
    fun prevented_isSkippedForTheSession_countsNothing_andTheNextOneShows() {
        engine.onSessionStarted()
        load(msg("a"), msg("b", priority = 1))
        displays.getValue("a").prevented()
        advance(500)
        assertEquals(listOf("show:a", "show:b"), log)
        assertEquals(null, state["a"])
        showAndClose("b")
        advance(10_000)
        assertEquals(1, log.count { it == "show:a" })

        engine.onBackground()
        engine.onSessionStarted() // not used up: a ONCE message may show in the next Session
        assertEquals("show:a", log.last())
    }

    @Test
    fun preventedPreview_doesNotSkipThePublishedMessage() {
        engine.onSessionStarted()
        engine.showPreview(msg("a"))
        displays.getValue("a").prevented()
        load(msg("a"))
        advance(500)
        assertEquals(listOf("show:a", "show:a"), log)
    }

    @Test
    fun startAt_firesAfterJitter_andShowsWhenTheFileIsUnchanged() {
        engine.onSessionStarted()
        load(msg("sched", startAt = wallBase + now + 60_000))
        assertTrue(log.isEmpty())
        advance(60_000)
        assertTrue(log.isEmpty()) // jitter
        advance(1_000)
        advance(0)
        assertEquals(listOf("show:sched"), log)
    }

    @Test
    fun startAt_newerFile_downloadsFirst() {
        startCheckDecision = IamStartCheck.Decision.REFRESH
        engine.onSessionStarted()
        load(msg("sched", startAt = wallBase + now + 1_000))
        advance(2_000)
        advance(0)
        assertEquals(1, refreshRequested)
        assertTrue(log.isEmpty())
    }

    @Test
    fun startAt_checkTimesOut_showsAnyway() {
        startCheckDecision = null // never answers
        engine.onSessionStarted()
        load(msg("sched", startAt = wallBase + now + 1_000))
        advance(2_000 + IamDisplayEngine.START_CHECK_TIMEOUT_MS)
        assertEquals(listOf("show:sched"), log)
    }

    @Test
    fun endAt_passed_nothingShows_andTurningIamOff_dismisses() {
        engine.onSessionStarted()
        load(msg("old", endAt = wallBase + now - 1), msg("live"))
        assertEquals(listOf("show:live"), log)
        displays.getValue("live").rendered()
        load(msg("live"), snap = snapshot(enabled = false))
        assertEquals("dismiss:live:SYSTEM", log.last())
        assertNull(engine.showingId)
    }

    @Test
    fun aMessageOnScreen_closesWithExpired_whenANewerFileDropsIt_andTheQueueMovesOn() {
        engine.onSessionStarted()
        load(msg("a"), msg("b", priority = 2))
        displays.getValue("a").rendered()
        // Paused in the console: the newer file has only "b".
        load(msg("b"))
        assertEquals("dismiss:a:EXPIRED", log.last())
        assertNull(engine.showingId)
        advance(500)
        assertEquals("show:b", log.last())
    }

    @Test
    fun aMessageOnScreen_stays_whenStillInTheFile_editedThere_orTheFileIsMissing() {
        engine.onSessionStarted()
        load(msg("a"))
        displays.getValue("a").rendered()
        load(msg("a", priority = 9)) // edited, still published
        engine.onSnapshot(snapshot().copy(messages = null), emptyList()) // no file says nothing
        assertEquals(listOf("show:a"), log)
        assertEquals("a", engine.showingId)
    }

    @Test
    fun aPreviewOnScreen_isNotClosed_byANewerFile() {
        engine.onSessionStarted()
        engine.showPreview(msg("p"))
        displays.getValue("p").rendered()
        load(msg("b"))
        assertTrue(log.none { it.startsWith("dismiss:p") })
        assertEquals("p", engine.showingId)
    }

    @Test
    fun appOpen_withAnOldSavedFile_showsNothingUntilTheCdnConfirmsIt() {
        startCheckDecision = null
        load(msg("a"), snap = hourOld) // the saved file loads before the session starts, as in the app
        engine.onSessionStarted()
        assertTrue(log.isEmpty())
        assertTrue(pendingCheck != null)
        pendingCheck!!(IamStartCheck.Decision.SHOW)
        advance(0)
        assertEquals(listOf("show:a"), log)
    }

    @Test
    fun appOpen_newerFileOnTheCdn_aPausedMessageNeverShows() {
        startCheckDecision = IamStartCheck.Decision.REFRESH
        load(msg("paused"), snap = hourOld)
        engine.onSessionStarted()
        advance(0)
        assertEquals(1, refreshRequested)
        assertTrue(log.isEmpty())
        load(msg("new")) // the fresh download no longer has "paused"
        advance(IamDisplayEngine.FRESH_HOLD_MAX_MS)
        assertEquals(listOf("show:new"), log)
    }

    @Test
    fun appOpen_checkNeverAnswers_showsFromTheSavedFileAfterTheLimit() {
        startCheckDecision = null
        engine.onSessionStarted()
        load(msg("a"), snap = hourOld)
        advance(IamDisplayEngine.FRESH_HOLD_MAX_MS - 1)
        assertTrue(log.isEmpty())
        advance(1)
        assertEquals(listOf("show:a"), log)
    }

    @Test
    fun appOpen_fileFetchedMomentsAgo_showsAtOnce_withoutACheck() {
        startCheckDecision = null
        engine.onSessionStarted()
        load(msg("a"))
        assertEquals(listOf("show:a"), log)
        assertNull(pendingCheck)
    }

    @Test
    fun appOpen_holdDoesNotDelayAPreview() {
        startCheckDecision = null
        load(msg("a"), snap = hourOld)
        engine.onSessionStarted()
        engine.showPreview(msg("p"))
        assertEquals(listOf("show:p"), log)
    }

    private fun inLanguage(html: String) = msg("wheel", custom("demo", "spin")).copy(html = html)

    @Test
    fun triggerRightAfterALanguageChange_showsTheNewLanguage_once() {
        engine.onSessionStarted()
        load(inLanguage("gu"))

        engine.onLanguageChanging(1)
        triggers.add("demo", "spin")
        advance(300)
        assertEquals(emptyList<String>(), log)
        load(inLanguage("en")) // the saved fallback, until the download answers
        assertEquals(emptyList<String>(), log)

        load(inLanguage("ar"))
        engine.onLanguageSettled(1)

        assertEquals(listOf("show:wheel"), log)
        assertEquals("ar", displays.getValue("wheel").message.html)
        showAndClose("wheel")
        advance(10_000)
        assertEquals(2, log.size)
    }

    @Test
    fun languageChange_ignoresTheAnswerForAnEarlierChange() {
        engine.onSessionStarted()
        load(inLanguage("en"))
        engine.onLanguageChanging(1)
        engine.onLanguageChanging(2)
        triggers.add("demo", "spin")
        load(inLanguage("hi"))
        engine.onLanguageSettled(1)
        assertEquals(emptyList<String>(), log)
        load(inLanguage("ar"))
        engine.onLanguageSettled(2)
        assertEquals("ar", displays.getValue("wheel").message.html)
    }

    @Test
    fun languageChange_neverAnswered_stopsWaitingAfterTheLimit_andNeverDelaysAPreview() {
        engine.onSessionStarted()
        load(msg("a", custom("k", "v")))
        engine.onLanguageChanging(1)
        engine.showPreview(msg("preview"))
        assertEquals(listOf("show:preview"), log)
        showAndClose("preview")
        triggers.add("k", "v")
        advance(4_999)
        assertEquals(2, log.size)
        advance(1)
        assertEquals("show:a", log.last())
    }

    @Test
    fun displayCounters_arePerInstall_andSurviveARestart() {
        engine.onSessionStarted()
        load(msg("a", redisplay = IamRedisplay(IamRedisplayMode.LIMITED, limit = 2, delaySeconds = 0)))
        showAndClose("a")
        val reloaded = IamDisplayState(tmp.root.listFiles()!!.first())
        assertEquals(1, reloaded["a"]!!.count)
        assertEquals(wallBase + now, reloaded.lastShownAnyMs)
    }

    @Test
    fun displayCounters_survive_aMessageLeavingTheFile_andAMissingMessagesFile() {
        engine.onSessionStarted()
        load(msg("a"))
        showAndClose("a")
        // Paused in the console: the file no longer has it.
        load(msg("b"))
        assertEquals(1, state["a"]!!.count)
        // A language with no saved file yet: no messages file at all.
        engine.onSnapshot(snapshot().copy(messages = null), emptyList())
        assertEquals(1, state["a"]!!.count)
        // Back (resumed): ONCE still holds.
        log.clear()
        engine.onSessionStarted()
        load(msg("a"))
        assertTrue(log.none { it == "show:a" })
    }

    @Test
    fun displayCounters_areForgotten_afterNinetyDaysOutOfEveryFile() {
        engine.onSessionStarted()
        load(msg("a"))
        showAndClose("a")
        now += IamDisplayState.PRUNE_AFTER_MS + 1
        load(msg("b"))
        assertNull(state["a"])
    }

    @Test
    fun preview_jumpsTheQueue_andIgnoresPaused() {
        engine.onSessionStarted()
        engine.paused = true
        load(msg("a", priority = 100))
        engine.showPreview(msg("p"))
        assertEquals(listOf("show:p"), log)
    }

    @Test
    fun aNewPreview_replacesTheOneOnScreen() {
        engine.onSessionStarted()
        engine.showPreview(msg("p1"))
        displays.getValue("p1").rendered()
        engine.showPreview(msg("p2"))
        advance(1_000)
        assertEquals(listOf("show:p1", "dismiss:p1:SYSTEM", "show:p2"), log)
        // The same message sent again, after an edit.
        displays.getValue("p2").rendered()
        engine.showPreview(msg("p2", priority = 7))
        advance(1_000)
        assertEquals(listOf("show:p1", "dismiss:p1:SYSTEM", "show:p2", "dismiss:p2:SYSTEM", "show:p2"), log)
        assertEquals(7, displays.getValue("p2").message.delivery.priority)
    }

    @Test
    fun appOpen_newerFileOnTheCdn_anEditedMessageStillShows_once() {
        startCheckDecision = IamStartCheck.Decision.REFRESH
        load(msg("a"), snap = hourOld)
        engine.onSessionStarted()
        advance(0)
        load(msg("a", priority = 5)) // edited since the last download
        assertEquals(listOf("show:a"), log)
        showAndClose("a")
        load(msg("a", priority = 6)) // edited again after showing: still once per Session
        advance(10_000)
        assertEquals(1, log.count { it == "show:a" })
    }
}
