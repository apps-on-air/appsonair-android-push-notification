package com.appsonair.apppush.iam

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.appsonair.apppush.AppPushService
import com.appsonair.apppush.LogLevel
import com.appsonair.apppush.PushInternalHooks
import com.appsonair.apppush.PushInternalListener
import com.appsonair.apppush.PushError
import com.appsonair.apppush.iam.render.IamWebViewPool
import com.appsonair.apppush.services.PushApiService
import org.json.JSONObject
import java.util.EnumSet
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Receives an applied Subscription config. Later parts of IAM (triggers, queue, presenter)
 * register here to act on the IAM on/off switch.
 */
internal fun interface IamConfigListener {
    /**
     * [current] replaced [previous]. Runs on the `aoa-iam` executor. [previous] is the config
     * before this one, which is the never-received default on a first install.
     */
    fun onConfigApplied(previous: IamSubscriptionConfig, current: IamSubscriptionConfig)
}

/** Told when the content of the saved files in the snapshot changed (not on a mere re-check). */
internal fun interface IamSnapshotListener {
    /** Runs on the `aoa-iam` executor. */
    fun onSnapshotChanged(previous: IamSnapshot, current: IamSnapshot)
}

/**
 * Everything IAM decides from, as one immutable value: the Subscription config and the two
 * saved CDN files (§8.4). Swapped whole, so a reader never sees a half-updated state.
 */
internal data class IamSnapshot(
    val config: IamSubscriptionConfig = IamSubscriptionConfig(),
    val segments: CachedCdnFile? = null,
    val messages: CachedCdnFile? = null,
    /** Language of [messages]: the first of the fallback chain that had a file. */
    val messagesLanguage: String? = null,
    /** Server time minus device time from the last CDN `Date` header; 0 until one is seen. */
    val clockOffsetMs: Long = 0
) {
    /**
     * Both files were checked successfully within the last 72 h (M27). Past that, nothing is
     * eligible until a check succeeds.
     */
    fun isFresh(nowMs: Long): Boolean {
        val oldest = minOf(segments?.meta?.fetchedAtMs ?: return false, messages?.meta?.fetchedAtMs ?: return false)
        return nowMs - oldest <= STALE_LIMIT_MS
    }

    companion object {
        const val STALE_LIMIT_MS = 72 * 60 * 60 * 1000L
    }
}

/** A language change the messages file has to follow. Changes are numbered; a later one has a higher number. */
internal interface IamLanguageListener {
    /** On the thread that called `setLanguage()`, before it returns. */
    fun onLanguageChanging(change: Int)
    /** aoa-iam: the messages file for [change] was downloaded, confirmed or could not be fetched. */
    fun onLanguageSettled(change: Int)
}

/**
 * Owns in-app messaging state. Every state change runs on one serial executor (`aoa-iam`);
 * downloads run on a small IO pool and post their results back. The current state is an
 * immutable [IamSnapshot] behind a volatile field (§8.4).
 *
 * Done so far: the Subscription config (A2) and the CDN refresh and cache (A3). Eligibility (A4),
 * triggers and queue (A5) and the presenter (A6/A7) hang off the listeners.
 */
internal object IamController : PushInternalListener {

    /** Minimum time between foreground re-checks of the files (Q24, 15 min to start). */
    const val FOREGROUND_MIN_INTERVAL_MS = 15 * 60 * 1000L

    /** Waits after a refresh failed on every CDN; at most this many per Session (§8.4). */
    private val RETRY_DELAYS_MS = longArrayOf(5_000, 15_000, 45_000)

    private enum class Kind { SEGMENTS, MESSAGES }

    @Volatile var snapshot: IamSnapshot = IamSnapshot()
        private set

    /** The config in force. Never-received default (IAM off) until one is loaded or received. */
    val config: IamSubscriptionConfig get() = snapshot.config

    // Test seams.
    internal var executor: Executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "aoa-iam").apply { isDaemon = true }
    }
    internal var ioExecutor: Executor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "aoa-iam-io").apply { isDaemon = true }
    }
    internal var clock: () -> Long = { System.currentTimeMillis() }
    internal var transport: CdnTransport? = null
    internal var scheduler: (delayMs: Long, task: Runnable) -> Unit = { delayMs, task ->
        mainHandler.postDelayed(task, delayMs)
    }
    internal var languageProvider: () -> String = { AppPushService.language }
    internal var consentProvider: () -> Boolean = { AppPushService.hasConsent }

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val configListeners = CopyOnWriteArrayList<IamConfigListener>()
    private val snapshotListeners = CopyOnWriteArrayList<IamSnapshotListener>()
    @Volatile internal var languageListener: IamLanguageListener? = null
    private val languageChanges = AtomicInteger()
    private var configStore: IamConfigStore? = null
    private var fileStore: IamFileStore? = null
    private var fetcher: CdnResourceFetcher? = null
    @Volatile private var started = false

    // Touched on aoa-iam only.
    private val running = EnumSet.noneOf(Kind::class.java)
    private val rerun = EnumSet.noneOf(Kind::class.java)
    private var retriesThisSession = 0
    /** Bumped to cancel scheduled retries (IAM off, consent withdrawn). */
    private var retryGeneration = 0
    private var foregroundsSeen = 0
    /** The last language change taken up, and the last one reported as settled. */
    private var languageChange = 0
    @Volatile private var settledLanguageChange = 0

    fun addConfigListener(listener: IamConfigListener) { configListeners.addIfAbsent(listener) }
    fun removeConfigListener(listener: IamConfigListener) { configListeners.remove(listener) }
    fun addSnapshotListener(listener: IamSnapshotListener) { snapshotListeners.addIfAbsent(listener) }
    fun removeSnapshotListener(listener: IamSnapshotListener) { snapshotListeners.remove(listener) }

    /**
     * Called from `AppPushService.initialize()`, before registration. Loads the saved config and
     * files so a slow or failed Subscription call never delays the first message (cold start).
     * On a first install nothing is fetched until the Subscription response brings `cdnDomains`
     * and `isIAMEnabled`: the SDK has no built-in CDN.
     */
    fun start(context: Context, appId: String) {
        synchronized(this) {
            if (started) return
            started = true
        }
        val app = context.applicationContext
        // Registers for memory trims; creates no WebView (§8.6: never in initialize()).
        IamWebViewPool.init(app)
        configStore = IamConfigStore(app, appId)
        val files = IamFileStore(IamConfigStore.dir(app), appId.ifBlank { null }).also { fileStore = it }
        // The files live under the app id: without one there is nothing to fetch. initialize()
        // already logs the missing manifest entry as an error.
        fetcher = if (appId.isBlank()) null
        else CdnResourceFetcher(transport ?: OkHttpCdnTransport(PushApiService.client), files, appId) { clock() }
        PushInternalHooks.add(this)

        executor.execute {
            val savedConfig = configStore?.load()
            val (language, messages) = loadSavedMessages(languageProvider())
            val loaded = IamSnapshot(
                config = savedConfig ?: IamSubscriptionConfig(),
                segments = files.load(CdnResource.Segments),
                messages = messages,
                messagesLanguage = language
            )
            val previous = snapshot
            snapshot = loaded
            AppPushService.log(
                "IAM: started. enabled=${loaded.config.isIAMEnabled} cdnDomains=${loaded.config.cdnDomains} " +
                    "segments=${loaded.segments != null} messages=${loaded.messagesLanguage}",
                LogLevel.DEBUG
            )
            if (savedConfig != null) notifyConfig(previous.config, loaded.config)
            if (loaded.segments != null || loaded.messages != null) notifySnapshot(previous, loaded)
        }
    }

    // MARK: - Hooks from the push core

    override fun onSubscriptionResponse(body: JSONObject) {
        if (!started) return
        executor.execute { applyConfig(body, "subscription response") }
    }

    override fun onSessionResponse(body: JSONObject) {
        if (!started) return
        executor.execute { applyConfig(body, "session start response") }
    }

    override fun onSessionStarted(startedAtMs: Long) {
        if (!started) return
        executor.execute { retriesThisSession = 0 }
    }

    override fun onForeground() {
        if (!started) return
        executor.execute {
            // The launch foreground is covered by the registration that follows it.
            if (++foregroundsSeen == 1) return@execute
            if (!snapshot.config.isIAMEnabled) return@execute
            val lastCheck = minOf(
                snapshot.segments?.meta?.fetchedAtMs ?: 0L,
                snapshot.messages?.meta?.fetchedAtMs ?: 0L
            )
            if (clock() - lastCheck < FOREGROUND_MIN_INTERVAL_MS) return@execute
            refresh(Kind.entries, "foreground")
        }
    }

    override fun onLanguageChanged(language: String) {
        if (!started) return
        val wanted = CdnResource.languageCandidates(language).first()
        // Told at once: a trigger set right after setLanguage() must not show the old language.
        val changing = wanted != snapshot.messagesLanguage || settledLanguageChange != languageChanges.get()
        val change = if (changing) languageChanges.incrementAndGet() else null
        if (change != null) languageListener?.onLanguageChanging(change)
        executor.execute {
            if (change != null) languageChange = change
            if (wanted != snapshot.messagesLanguage) {
                // Show the new language's saved file, if any, until the refresh answers.
                val (savedLanguage, saved) = loadSavedMessages(language)
                swap(snapshot.copy(messages = saved, messagesLanguage = savedLanguage), contentChanged = true)
            }
            refresh(listOf(Kind.MESSAGES), "language changed to $language")
            settleLanguage()
        }
    }

    override fun onConsentChanged(granted: Boolean) {
        if (!started) return
        executor.execute {
            if (!granted) {
                retryGeneration++
                AppPushService.log("IAM: consent withdrawn — fetches stopped. Saved files kept.", LogLevel.INFO)
            } else if (snapshot.config.isIAMEnabled) {
                refresh(Kind.entries, "consent given")
            }
        }
    }

    /**
     * The logged-in user left: forget the messages picked for them, on disk too, so they don't
     * show to the next user before the backend answers.
     */
    override fun onUserLeft() {
        if (!started) return
        executor.execute {
            val previous = snapshot.config
            if (previous.specificPeopleMessageIds.isEmpty()) return@execute
            val next = previous.copy(specificPeopleMessageIds = emptySet())
            configStore?.save(next)
            snapshot = snapshot.copy(config = next)
            notifyConfig(previous, next)
        }
    }

    /** A scheduled message's start check saw a newer messages file (M20): fetch it now. */
    fun refreshMessages(reason: String) {
        if (!started) return
        executor.execute { refresh(listOf(Kind.MESSAGES), reason) }
    }

    // MARK: - Config (A2)

    private fun applyConfig(body: JSONObject, source: String) {
        if (!SubscriptionConfigParser.hasConfig(body)) {
            // The backend could not build the config: the saved one stays (§8.3).
            AppPushService.log("IAM: $source has no in-app messaging config — saved config kept.", LogLevel.DEBUG)
            return
        }
        val previous = snapshot.config
        val result = SubscriptionConfigParser.parse(body, previous, clock())
        if (result.warnings.isNotEmpty()) {
            AppPushService.log(
                "IAM: $source fields kept at their last value — ${result.warnings.joinToString("; ")}",
                LogLevel.WARN
            )
        }
        val next = result.config
        // Used for this run even if the write fails; the next response tries the write again.
        configStore?.save(next)
        snapshot = snapshot.copy(config = next)

        when {
            previous.isIAMEnabled && !next.isIAMEnabled ->
                AppPushService.log("IAM: turned off for this app — nothing will be shown.", LogLevel.INFO)
            !previous.isIAMEnabled && next.isIAMEnabled ->
                AppPushService.log("IAM: turned on. cdnDomains=${next.cdnDomains}", LogLevel.INFO)
            else ->
                AppPushService.log("IAM: config applied. enabled=${next.isIAMEnabled}", LogLevel.DEBUG)
        }
        notifyConfig(previous, next)

        if (next.isIAMEnabled) {
            // Every registration and session start response re-checks both files (M3, D2).
            refresh(Kind.entries, source)
        } else {
            retryGeneration++
        }
    }

    // MARK: - CDN refresh (A3)

    private fun mayFetch(): Boolean {
        val config = snapshot.config
        return started && consentProvider() && config.isIAMEnabled
    }

    /** Only the domains the backend sent: there is no built-in CDN, so nothing is fetched until it sends one. */
    private fun domains(): List<String> = snapshot.config.cdnDomains

    /** Starts a refresh of each kind, or marks it to run again if one is already in flight. aoa-iam only. */
    private fun refresh(kinds: List<Kind>, reason: String) {
        val fetcher = fetcher ?: return
        for (kind in kinds) {
            if (!mayFetch()) {
                AppPushService.log("IAM: $kind refresh skipped ($reason) — IAM off or no consent.", LogLevel.DEBUG)
                continue
            }
            val domains = domains()
            if (domains.isEmpty()) {
                AppPushService.log("IAM: $kind refresh skipped ($reason) — the backend has sent no CDN domain yet.", LogLevel.DEBUG)
                continue
            }
            if (kind in running) {
                rerun += kind
                continue
            }
            running += kind
            val language = languageProvider()
            AppPushService.log("IAM: refreshing $kind ($reason).", LogLevel.DEBUG)
            ioExecutor.execute {
                val (resource, outcome) = try {
                    when (kind) {
                        Kind.SEGMENTS -> CdnResource.Segments to fetcher.fetch(CdnResource.Segments, domains)
                        Kind.MESSAGES -> fetchMessages(fetcher, language, domains)
                    }
                } catch (t: Throwable) {
                    AppPushService.log("IAM: $kind refresh crashed.", LogLevel.ERROR, t)
                    null to FetchOutcome.Failed(t.toString(), allNotFound = false)
                }
                executor.execute { onFetched(kind, resource, outcome, fetcher.clockOffsetMs) }
            }
        }
    }

    /** Walks the language chain; moves on only when every CDN said the file does not exist. */
    private fun fetchMessages(
        fetcher: CdnResourceFetcher,
        language: String,
        domains: List<String>
    ): Pair<CdnResource, FetchOutcome> {
        val candidates = CdnResource.languageCandidates(language)
        for ((i, lang) in candidates.withIndex()) {
            val resource = CdnResource.Messages(lang)
            val outcome = fetcher.fetch(resource, domains)
            val last = i == candidates.lastIndex
            if (!last && outcome is FetchOutcome.Failed && outcome.allNotFound) {
                AppPushService.log("IAM: no messages file for \"$lang\" — trying \"${candidates[i + 1]}\".", LogLevel.DEBUG)
                continue
            }
            return resource to outcome
        }
        error("languageCandidates is never empty")
    }

    private fun onFetched(kind: Kind, resource: CdnResource?, outcome: FetchOutcome, clockOffsetMs: Long?) {
        running -= kind
        val current = snapshot
        val language = (resource as? CdnResource.Messages)?.language
        var next = current.copy(clockOffsetMs = clockOffsetMs ?: current.clockOffsetMs)
        var contentChanged = false

        when (outcome) {
            is FetchOutcome.Updated -> {
                next = next.with(kind, outcome.file, language)
                contentChanged = true
            }
            is FetchOutcome.Unchanged -> {
                val held = if (kind == Kind.SEGMENTS) current.segments
                else current.messages.takeIf { current.messagesLanguage == language }
                // Unchanged against a file not in memory (another language): read it from disk.
                val file = held?.let { CachedCdnFile(it.body, it.json, outcome.meta) }
                    ?: resource?.let { fileStore?.load(it) }
                if (file != null) {
                    contentChanged = held == null
                    next = next.with(kind, file, language)
                }
            }
            is FetchOutcome.Failed -> {
                val held = if (kind == Kind.SEGMENTS) current.segments else current.messages
                // Nothing saved to fall back on: the app can't show messages until a check succeeds.
                if (held == null && mayFetch()) {
                    AppPushService.emitError(PushError(PushError.Code.IAM_FETCH_FAILED, "In-app $kind file: ${outcome.reason}"))
                }
                scheduleRetry(kind)
            }
        }
        swap(next, contentChanged)

        if (kind in rerun) {
            rerun -= kind
            refresh(listOf(kind), "requested again while running")
        }
        settleLanguage()
    }

    /** Reports the last language change once no messages download is running for it. aoa-iam only. */
    private fun settleLanguage() {
        if (Kind.MESSAGES in running || settledLanguageChange == languageChange) return
        settledLanguageChange = languageChange
        languageListener?.onLanguageSettled(languageChange)
    }

    private fun IamSnapshot.with(kind: Kind, file: CachedCdnFile, language: String?) = when (kind) {
        Kind.SEGMENTS -> copy(segments = file)
        Kind.MESSAGES -> copy(messages = file, messagesLanguage = language)
    }

    private fun scheduleRetry(kind: Kind) {
        if (retriesThisSession >= RETRY_DELAYS_MS.size) {
            AppPushService.log("IAM: $kind retries used up for this session — next try on a later check.", LogLevel.DEBUG)
            return
        }
        val delayMs = RETRY_DELAYS_MS[retriesThisSession++]
        val generation = retryGeneration
        AppPushService.log("IAM: retrying $kind in ${delayMs}ms.", LogLevel.DEBUG)
        scheduler(delayMs, Runnable {
            executor.execute { if (generation == retryGeneration) refresh(listOf(kind), "retry") }
        })
    }

    /** The first language in the chain that has a valid saved file. */
    private fun loadSavedMessages(language: String): Pair<String?, CachedCdnFile?> {
        val store = fileStore ?: return null to null
        for (lang in CdnResource.languageCandidates(language)) {
            store.load(CdnResource.Messages(lang))?.let { return lang to it }
        }
        return null to null
    }

    // MARK: - State and listeners

    private fun swap(next: IamSnapshot, contentChanged: Boolean) {
        val previous = snapshot
        snapshot = next
        if (contentChanged) notifySnapshot(previous, next)
    }

    private fun notifyConfig(previous: IamSubscriptionConfig, current: IamSubscriptionConfig) {
        for (listener in configListeners) {
            try {
                listener.onConfigApplied(previous, current)
            } catch (t: Throwable) {
                AppPushService.log("IAM: config listener threw — skipped.", LogLevel.ERROR, t)
            }
        }
    }

    private fun notifySnapshot(previous: IamSnapshot, current: IamSnapshot) {
        for (listener in snapshotListeners) {
            try {
                listener.onSnapshotChanged(previous, current)
            } catch (t: Throwable) {
                AppPushService.log("IAM: snapshot listener threw — skipped.", LogLevel.ERROR, t)
            }
        }
    }

    /** Puts the controller back to its first-launch state. Tests only. */
    internal fun resetForTests() {
        PushInternalHooks.remove(this)
        configListeners.clear()
        snapshotListeners.clear()
        languageListener = null
        languageChanges.set(0)
        languageChange = 0
        settledLanguageChange = 0
        configStore = null
        fileStore = null
        fetcher = null
        snapshot = IamSnapshot()
        running.clear()
        rerun.clear()
        retriesThisSession = 0
        retryGeneration++
        foregroundsSeen = 0
        started = false
    }
}
