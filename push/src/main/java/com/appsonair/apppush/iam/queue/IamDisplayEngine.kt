package com.appsonair.apppush.iam.queue

import android.app.Activity
import com.appsonair.apppush.AppPushService
import com.appsonair.apppush.LogLevel
import com.appsonair.apppush.iam.IamSnapshot
import com.appsonair.apppush.iam.action.IamClickResult
import com.appsonair.apppush.iam.action.IamDismissReason
import com.appsonair.apppush.iam.action.IamErrorCode
import com.appsonair.apppush.iam.container.IamPresenterListener
import com.appsonair.apppush.iam.model.IamMessage
import com.appsonair.apppush.iam.render.Cancellable
import com.appsonair.apppush.iam.trigger.IamTriggerContext
import com.appsonair.apppush.iam.trigger.IamTriggerEvaluator
import com.appsonair.apppush.iam.trigger.IamTriggerStore

/** One message on screen, as the engine drives it. [com.appsonair.apppush.iam.container.IamPresenter] in production. */
internal interface IamDisplay {
    /** False when it could not start; the listener has then already been told it was dismissed. */
    fun show(activity: Activity): Boolean
    fun dismiss(reason: IamDismissReason)
}

internal typealias IamDisplayFactory =
    (message: IamMessage, listener: IamPresenterListener, moreQueued: () -> Boolean) -> IamDisplay

/**
 * Decides when each message shows (§4.4, §8.5). Main thread only.
 *
 * - Evaluates on Session start (app open), trigger changes, timers, new files, foreground and
 *   after each message closes. A message is queued when it is eligible ([IamEligibility]) and its
 *   triggers match. App-open messages: once per Session. Trigger messages show again only when
 *   a key they use changed since they last showed ("re-triggered") and redisplay allows.
 * - One timer for the soonest `SESSION_TIME` / `MIN_TIME_SINCE` condition that could become true,
 *   and one for the soonest `start_at`; both paused in the background.
 * - `start_at` timer: 0–3 s jitter, then [IamStartCheck] with a 2 s limit (M20).
 * - App open: when the saved messages file is older than [FRESH_FILE_MS], the queue is held
 *   until [IamStartCheck] confirms it (or a newer file is downloaded), at most [FRESH_HOLD_MAX_MS].
 *   So a message paused in the console does not flash up from the saved copy. Previews skip it.
 * - Language change: the queue is held until the new language's file has answered, at most
 *   [LANGUAGE_HOLD_MAX_MS], so a trigger set right after `setLanguage()` shows the new language.
 *   Previews skip it.
 * - Queue: one message at a time, 500 ms gap, held while [paused] or a message shows. The head is
 *   re-checked just before it shows. No resumed Activity: held until one resumes; after 10 s it
 *   goes behind messages queued since. A render failure requeues once, then skips for the Session.
 *   One the app prevented (`preventDefault()`) is skipped for the Session at once.
 */
internal class IamDisplayEngine(
    private val triggers: IamTriggerStore,
    private val state: IamDisplayState,
    private val eligibility: IamEligibility,
    private val displayFactory: IamDisplayFactory,
    private val resumedActivity: () -> Activity?,
    private val schedule: (delayMs: Long, task: Runnable) -> Cancellable,
    private val uptime: () -> Long,
    private val wallClock: () -> Long,
    private val startCheck: ((IamSnapshot, (IamStartCheck.Decision) -> Unit) -> Unit)? = null,
    private val requestMessagesRefresh: (reason: String) -> Unit = {},
    private val jitterMs: () -> Long = { (Math.random() * MAX_START_JITTER_MS).toLong() },
    private val warmUp: () -> Unit = {},
    /** A8: lifecycle, click and error events go out from here. */
    var events: IamPresenterListener? = null
) {
    private var snapshot = IamSnapshot()
    private var messages: List<IamMessage> = emptyList()
    private val queue = IamDisplayQueue()

    private var showing: Pair<IamMessage, IamDisplay>? = null
    private var showingEntry: IamDisplayQueue.Entry? = null
    private var lastDismissAt: Long? = null

    /** `paused` from the public API (A8): dismisses with PAUSED and holds the queue. */
    var paused = false
        set(value) {
            if (field == value) return
            field = value
            if (value) showing?.second?.dismiss(IamDismissReason.PAUSED) else pump()
        }

    // Session state, per process.
    private var sessionActive = false
    private var foreground = false
    private var foregroundSince = 0L
    private var foregroundAccumMs = 0L
    private val appOpenHandled = mutableSetOf<String>()
    private val shownThisSession = mutableSetOf<String>()
    private val skippedThisSession = mutableSetOf<String>()
    /** Trigger sequence when each message last showed in this process. */
    private val lastShownSeq = HashMap<String, Long>()

    private var triggerTimer: Cancellable? = null
    private var startTimer: Cancellable? = null
    private var pumpTimer: Cancellable? = null
    private var activityWait: Cancellable? = null

    // App-open hold: nothing but previews shows until the saved messages file is known current.
    private var holdForFreshFile = false
    private var holdStartedWallMs = 0L
    private var holdCheckStarted = false
    private var holdTimeout: Cancellable? = null

    /** The language change whose messages file is awaited, see [onLanguageChanging]. */
    private var awaitedLanguageChange: Int? = null
    private var languageTimeout: Cancellable? = null

    // MARK: - Inputs

    /**
     * A new Session started. App-open messages that already showed stay away until the app is
     * killed and opened again; one that was never seen may match once more.
     */
    fun onSessionStarted() {
        sessionActive = true
        foregroundAccumMs = 0
        foregroundSince = uptime()
        foreground = true
        appOpenHandled.retainAll(lastShownSeq.keys)
        shownThisSession.clear()
        skippedThisSession.clear()
        beginFreshnessHold()
        evaluate("session start")
    }

    fun onForeground() {
        if (foreground) return
        foreground = true
        foregroundSince = uptime()
        evaluate("foreground")
    }

    fun onBackground() {
        if (!foreground) return
        foregroundAccumMs += uptime() - foregroundSince
        foreground = false
        cancelTimers()
    }

    fun onTriggersChanged(changedKeys: Set<String>) = evaluate("triggers ${changedKeys.joinToString()}")

    /** New files or config. [parsed] are the messages of [next], already parsed off main. */
    fun onSnapshot(next: IamSnapshot, parsed: List<IamMessage>) {
        snapshot = next
        messages = parsed
        // No messages file (e.g. a language with nothing saved yet) says nothing about what is published.
        if (next.messages != null) state.notePublished(parsed.mapTo(HashSet()) { it.id }, wallClock())
        if (!next.config.isIAMEnabled) return stopAll(IamDismissReason.SYSTEM, "IAM turned off")
        // Queued messages that are no longer published, or changed, go.
        val byId = parsed.associateBy { it.id }
        // They never showed, so a changed app-open message may queue again from the new file.
        queue.retain { entry ->
            (entry.message.isPreview || byId[entry.message.id] == entry.message)
                .also { kept -> if (!kept) appOpenHandled -= entry.message.id }
        }
        if (holdForFreshFile) {
            val file = next.messages
            if (file != null && file.meta.fetchedAtMs >= holdStartedWallMs) endFreshnessHold("messages file is current")
            else runFreshnessCheck()
        }
        // A message on screen that a newer file no longer has was paused, ended or deleted: close it.
        // Edited ones stay up. No messages file at all says nothing, and previews aren't in any file.
        if (next.messages != null) {
            showing?.takeIf { (m, _) -> !m.isPreview && m.id !in byId }?.let { (m, display) ->
                debug("${m.id} is no longer in the messages file — closing it (EXPIRED).")
                display.dismiss(IamDismissReason.EXPIRED)
            }
        }
        evaluate("new files")
    }

    /** The language changed: nothing but previews shows until [onLanguageSettled] for it. */
    fun onLanguageChanging(change: Int) {
        awaitedLanguageChange = change
        languageTimeout?.cancel()
        languageTimeout = schedule(LANGUAGE_HOLD_MAX_MS, Runnable {
            debug("the new language's messages took too long — no longer waiting.")
            onLanguageSettled(change)
        })
    }

    /** An answer for an earlier change than the awaited one is ignored. */
    fun onLanguageSettled(change: Int) {
        if (change < (awaitedLanguageChange ?: return)) return
        awaitedLanguageChange = null
        languageTimeout?.cancel(); languageTimeout = null
        pump()
    }

    /** Consent withdrawn: nothing may show (M37). */
    fun onConsentWithdrawn() = stopAll(IamDismissReason.SYSTEM, "consent withdrawn")

    /**
     * The logged-in user left (logout, or login as someone else): the message on screen closes,
     * and nothing picked for them shows any more. Queued messages stay: [pump] checks their
     * audience again. Test previews belong to the device, not the user.
     */
    fun onUserLeft() {
        snapshot = snapshot.copy(config = snapshot.config.copy(specificPeopleMessageIds = emptySet()))
        showing?.takeIf { !it.first.isPreview }?.let { (m, display) ->
            debug("the user left — closing ${m.id}.")
            display.dismiss(IamDismissReason.SYSTEM)
        }
    }

    fun onActivityResumed() {
        if (activityWait != null) { activityWait?.cancel(); activityWait = null }
        pump()
    }

    /**
     * A test preview (A8): shown at once, ignoring triggers, frequency, audience and [paused].
     * It replaces whatever is on screen, an earlier preview included, and any preview waiting.
     */
    fun showPreview(message: IamMessage) {
        queue.retain { !it.message.isPreview }
        queue.offer(message.copy(isPreview = true), uptime())
        showing?.second?.dismiss(IamDismissReason.SYSTEM)
        pump()
    }

    // MARK: - Evaluation

    private fun clockNow() = wallClock().let { IamClock(it, it + snapshot.clockOffsetMs, sessionElapsedMs()) }

    private fun sessionElapsedMs(): Long = foregroundAccumMs + if (foreground) uptime() - foregroundSince else 0

    private fun evaluate(reason: String) {
        if (!foreground || !sessionActive) return
        cancelTimers()
        val clock = clockNow()
        val context = IamTriggerContext(
            triggers = triggers.snapshot(),
            sessionElapsedMs = sessionElapsedMs(),
            sinceLastShownMs = state.lastShownAnyMs?.let { (clock.deviceMs - it).coerceAtLeast(0) },
            appOpen = false
        )
        var recheck: Long? = null
        var queued = 0
        for (m in messages) {
            if (m.id in skippedThisSession || m.id in queue || showing?.first?.id == m.id) continue
            if (eligibility.check(m, snapshot, clock) != null) continue
            if (!mayShowAgain(m)) continue
            val result = IamTriggerEvaluator.evaluate(m.delivery, context.copy(appOpen = m.id !in appOpenHandled))
            if (result.matched) {
                if (m.delivery.isOnAppOpen) appOpenHandled += m.id
                if (queue.offer(m, uptime())) queued++
            } else {
                result.recheckInMs?.let { recheck = minOf(recheck ?: Long.MAX_VALUE, it) }
            }
        }
        if (queued > 0) debug("$queued message(s) queued ($reason): ${queue.ids()}")
        recheck?.let { delay -> triggerTimer = schedule(delay, Runnable { triggerTimer = null; evaluate("timer") }) }
        armStartTimer(clock)
        pump()
        // IAM is on: warm a WebView so the first message (a trigger, a test preview) doesn't wait
        // for a renderer to start. Only when nothing is showing or about to: a message that shows
        // takes its own, and a second one would cost another renderer.
        if (snapshot.config.isIAMEnabled && showing == null && queue.isEmpty()) warmUp()
    }

    /** Re-trigger rule (§8.5): after showing in this process, only a changed trigger key brings it back. */
    private fun mayShowAgain(m: IamMessage): Boolean {
        val d = m.delivery
        if (d.isOnAppOpen) return true // once per app launch through appOpenHandled
        val seq = lastShownSeq[m.id] ?: return true
        if (d.triggerKeys.isNotEmpty()) return triggers.changedSince(d.triggerKeys, seq)
        // Timer-only triggers: once per Session.
        return m.id !in shownThisSession
    }

    private fun armStartTimer(clock: IamClock) {
        val next = messages.mapNotNull { m ->
            m.delivery.startAtMs?.takeIf { it > clock.serverMs && (m.delivery.endAtMs ?: Long.MAX_VALUE) > it }
        }.minOrNull() ?: return
        val delay = (next - clock.serverMs).coerceAtMost(MAX_TIMER_MS)
        startTimer = schedule(delay, Runnable { startTimer = null; onStartTimer() })
    }

    private fun onStartTimer() {
        val check = startCheck ?: return evaluate("start_at reached")
        val jitter = jitterMs().coerceIn(0, MAX_START_JITTER_MS)
        startTimer = schedule(jitter, Runnable {
            startTimer = null
            var answered = false
            val timeout = schedule(START_CHECK_TIMEOUT_MS, Runnable {
                if (!answered) { answered = true; evaluate("start_at reached (check timed out)") }
            })
            // Answers on the IO thread: hop back to main through the scheduler.
            check(snapshot) { decision ->
                schedule(0, Runnable {
                    if (answered) return@Runnable
                    answered = true
                    timeout.cancel()
                    when (decision) {
                        IamStartCheck.Decision.SHOW -> evaluate("start_at reached")
                        // The new file decides: onSnapshot evaluates again.
                        IamStartCheck.Decision.REFRESH -> requestMessagesRefresh("newer file at start_at")
                    }
                })
            }
        })
    }

    // MARK: - App-open freshness hold

    private fun beginFreshnessHold() {
        if (startCheck == null) return
        holdForFreshFile = true
        holdCheckStarted = false
        holdStartedWallMs = wallClock()
        holdTimeout?.cancel()
        holdTimeout = schedule(FRESH_HOLD_MAX_MS, Runnable {
            holdTimeout = null
            endFreshnessHold("CDN check took too long — showing from the saved file")
        })
        runFreshnessCheck()
    }

    /** One HEAD per hold, once the saved file is loaded. A file fetched moments ago needs none. */
    private fun runFreshnessCheck() {
        val check = startCheck ?: return
        if (!holdForFreshFile || holdCheckStarted) return
        val file = snapshot.messages ?: return
        if (wallClock() - file.meta.fetchedAtMs < FRESH_FILE_MS) return endFreshnessHold(null)
        holdCheckStarted = true
        debug("checking the saved messages file on the CDN before showing anything.")
        check(snapshot) { decision ->
            schedule(0, Runnable {
                if (!holdForFreshFile) return@Runnable
                when (decision) {
                    IamStartCheck.Decision.SHOW -> endFreshnessHold("saved messages file is current")
                    // The download decides: onSnapshot ends the hold.
                    IamStartCheck.Decision.REFRESH -> {
                        debug("a newer messages file is on the CDN — downloading it before showing.")
                        requestMessagesRefresh("newer file at app open")
                    }
                }
            })
        }
    }

    private fun endFreshnessHold(why: String?) {
        if (!holdForFreshFile) return
        holdForFreshFile = false
        holdTimeout?.cancel(); holdTimeout = null
        why?.let { debug(it) }
        pump()
    }

    private fun cancelTimers() {
        triggerTimer?.cancel(); triggerTimer = null
        startTimer?.cancel(); startTimer = null
    }

    // MARK: - Queue

    private fun pump() {
        if (showing != null || queue.isEmpty()) return
        val head = queue.peek() ?: return
        if (paused && !head.message.isPreview) return
        if (holdForFreshFile && !head.message.isPreview) return
        if (awaitedLanguageChange != null && !head.message.isPreview) return
        val gapLeft = lastDismissAt?.let { it + GAP_MS - uptime() } ?: 0
        if (gapLeft > 0) {
            if (pumpTimer == null) pumpTimer = schedule(gapLeft, Runnable { pumpTimer = null; pump() })
            return
        }
        val entry = queue.poll() ?: return
        val message = entry.message
        if (!message.isPreview) {
            eligibility.check(message, snapshot, clockNow())?.let { reason ->
                debug("${message.id} dropped just before showing — $reason.")
                return pump()
            }
        }
        val activity = resumedActivity() ?: run {
            queue.putBack(entry)
            waitForActivity(entry)
            return
        }
        show(entry, activity)
    }

    private fun waitForActivity(entry: IamDisplayQueue.Entry) {
        if (activityWait != null) return
        debug("no Activity in front — ${entry.message.id} waits.")
        activityWait = schedule(ACTIVITY_WAIT_MS, Runnable {
            activityWait = null
            // Still nothing to show on: behind whatever was queued meanwhile.
            if (queue.remove(entry.message.id) != null) queue.offer(entry.message, uptime(), entry.failures)
        })
    }

    private fun show(entry: IamDisplayQueue.Entry, activity: Activity) {
        val message = entry.message
        val display = displayFactory(message, Relay(entry), { queue.isNotEmpty() })
        showing = message to display
        showingEntry = entry
        debug("showing ${message.id}.")
        display.show(activity)
    }

    private fun stopAll(reason: IamDismissReason, why: String) {
        if (queue.isNotEmpty() || showing != null) debug("queue cleared — $why.")
        queue.clear()
        cancelTimers()
        activityWait?.cancel(); activityWait = null
        showing?.takeIf { !it.first.isPreview }?.second?.dismiss(reason)
    }

    private inner class Relay(private val entry: IamDisplayQueue.Entry) : IamPresenterListener {
        private val message = entry.message
        private var prevented = false

        override fun onDisplayed(message: IamMessage, timeToVisibleMs: Long?) {
            if (!message.isPreview) {
                state.recordShown(message.id, wallClock())
                lastShownSeq[message.id] = triggers.sequence
                shownThisSession += message.id
            }
            events?.onDisplayed(message, timeToVisibleMs)
        }

        override fun onDismissed(message: IamMessage, reason: IamDismissReason, wasDisplayed: Boolean) {
            if (showing?.first?.id == message.id) { showing = null; showingEntry = null }
            lastDismissAt = uptime()
            if (!wasDisplayed && reason == IamDismissReason.SYSTEM && !message.isPreview && !prevented) {
                if (entry.failures + 1 < MAX_RENDER_ATTEMPTS) queue.offer(message, uptime(), entry.failures + 1)
                else { skippedThisSession += message.id; debug("${message.id} failed twice — skipped for this Session.") }
            }
            events?.onDismissed(message, reason, wasDisplayed)
            // MIN_TIME_SINCE starts over; the queue moves after the gap.
            evaluate("message closed")
            pump()
        }

        override fun onWillDisplay(message: IamMessage): Boolean = events?.onWillDisplay(message) ?: true
        override fun onPrevented(message: IamMessage) {
            prevented = true
            // A prevented preview says nothing about the published message with the same id.
            if (!message.isPreview) skippedThisSession += message.id
            debug("${message.id} was prevented by the app.")
            events?.onPrevented(message)
        }
        override fun onClickRecorded(message: IamMessage, result: IamClickResult) { events?.onClickRecorded(message, result) }
        override fun onClick(message: IamMessage, result: IamClickResult) { events?.onClick(message, result) }
        override fun onPageView(message: IamMessage, pageId: String) { events?.onPageView(message, pageId) }
        override fun onWillDismiss(message: IamMessage, reason: IamDismissReason) { events?.onWillDismiss(message, reason) }
        override fun onError(message: IamMessage, code: IamErrorCode, detail: String) { events?.onError(message, code, detail) }
    }

    private fun debug(text: String) = AppPushService.log("IAM: $text", LogLevel.DEBUG)

    /** For tests and logs. */
    internal val queuedIds: List<String> get() = queue.ids()
    internal val showingId: String? get() = showing?.first?.id

    companion object {
        const val GAP_MS = 500L
        const val ACTIVITY_WAIT_MS = 10_000L
        const val MAX_START_JITTER_MS = 3_000L
        const val START_CHECK_TIMEOUT_MS = 2_000L
        /** A saved messages file younger than this is trusted at app open without a check. */
        const val FRESH_FILE_MS = 30_000L
        /** Longest the app-open hold waits (check + a download) before showing from the saved file. */
        const val FRESH_HOLD_MAX_MS = 4_000L
        /** Longest wait for the new language's messages file after `setLanguage()`. */
        const val LANGUAGE_HOLD_MAX_MS = 5_000L
        const val MAX_RENDER_ATTEMPTS = 2
        /** Long timers are re-armed on every evaluation anyway. */
        const val MAX_TIMER_MS = 6 * 60 * 60 * 1000L
    }
}
