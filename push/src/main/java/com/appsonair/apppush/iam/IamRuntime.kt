package com.appsonair.apppush.iam

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.appsonair.apppush.AppPushService
import com.appsonair.apppush.IInAppMessageClickListener
import com.appsonair.apppush.IInAppMessageLifecycleListener
import com.appsonair.apppush.IInAppMessageUrlHandler
import com.appsonair.apppush.LogLevel
import com.appsonair.apppush.PushError
import com.appsonair.apppush.PushInternalHooks
import com.appsonair.apppush.PushInternalListener
import com.appsonair.apppush.PushSessionManager
import com.appsonair.apppush.iam.action.AndroidActionEffects
import com.appsonair.apppush.iam.action.IamDismissReason
import com.appsonair.apppush.iam.container.IamPresenter
import com.appsonair.apppush.iam.container.IamPresenterListener
import com.appsonair.apppush.iam.events.IamEventQueue
import com.appsonair.apppush.iam.events.IamPreviews
import com.appsonair.apppush.iam.events.IamPublicEvents
import com.appsonair.apppush.iam.events.toPublic
import com.appsonair.apppush.iam.model.IamMessage
import com.appsonair.apppush.iam.model.IamMessageParser
import com.appsonair.apppush.iam.queue.IamDeviceEligibility
import com.appsonair.apppush.iam.queue.IamDeviceFacts
import com.appsonair.apppush.iam.queue.IamDisplay
import com.appsonair.apppush.iam.queue.IamDisplayEngine
import com.appsonair.apppush.iam.queue.IamDisplayState
import com.appsonair.apppush.iam.queue.IamStartCheck
import com.appsonair.apppush.iam.render.Cancellable
import com.appsonair.apppush.iam.render.IamWebViewPool
import com.appsonair.apppush.iam.trigger.IamTriggerStore
import com.appsonair.apppush.services.PushApiService
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Connects the display side of IAM to the push core, the controller and the public API
 * (`PushInAppMessages`): hooks and controller events, from whatever thread they come, reach
 * [IamDisplayEngine] on the main thread. Messages are parsed on the `aoa-iam` executor when the
 * file changes, never on main.
 */
internal object IamRuntime : PushInternalListener {

    // Public API state: usable before initialize(), applied once the engine exists.
    val triggers = IamTriggerStore()
    val lifecycleListeners = CopyOnWriteArrayList<IInAppMessageLifecycleListener>()
    val clickListeners = CopyOnWriteArrayList<IInAppMessageClickListener>()
    @Volatile var urlHandler: IInAppMessageUrlHandler? = null

    @Volatile private var pausedValue = false
    var paused: Boolean
        get() = pausedValue
        set(value) {
            pausedValue = value
            onMain { engine?.paused = value }
        }

    @Volatile var engine: IamDisplayEngine? = null
        private set
    @Volatile var previews: IamPreviews? = null
        private set
    private var events: IamEventQueue? = null

    private val main by lazy { Handler(Looper.getMainLooper()) }
    @Volatile private var parsed: List<IamMessage> = emptyList()
    @Volatile private var parsedFrom: CachedCdnFile? = null
    private lateinit var appContext: Context
    private var appVersion = ""

    fun start(context: Context, appId: String) {
        if (engine != null) return
        appContext = context.applicationContext
        appVersion = runCatching {
            appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName
        }.getOrNull().orEmpty()
        val dir = IamConfigStore.dir(appContext)
        val state = IamDisplayState(dir)
        val eventQueue = IamEventQueue(
            dir = dir,
            executor = IamController.executor,
            subscriptionId = { AppPushService.subscriptionId },
            schedule = { delay, task -> main.postDelayed(task, delay) }
        )
        events = eventQueue
        val startCheck = appId.takeIf { it.isNotBlank() }?.let {
            IamStartCheck(IamController.transport ?: OkHttpCdnTransport(PushApiService.client), it, IamController.ioExecutor)
        }
        val e = IamDisplayEngine(
            triggers = triggers,
            state = state,
            eligibility = IamDeviceEligibility(
                state = state,
                consent = { AppPushService.hasConsent },
                facts = {
                    IamDeviceFacts(
                        tags = HashMap(AppPushService.tags),
                        language = CdnResource.languageCandidates(AppPushService.language).first(),
                        appVersion = appVersion
                    )
                },
                warn = { AppPushService.log("IAM: $it", LogLevel.WARN) }
            ),
            displayFactory = ::presenter,
            resumedActivity = { AppPushService.resumedActivity },
            schedule = ::postDelayed,
            uptime = { SystemClock.uptimeMillis() },
            wallClock = { System.currentTimeMillis() },
            startCheck = startCheck?.let { check -> { snapshot, done -> check.run(snapshot, done) } },
            requestMessagesRefresh = { reason -> IamController.refreshMessages(reason) },
            warmUp = { IamWebViewPool.warmUp() },
            events = IamPublicEvents(
                lifecycle = { lifecycleListeners },
                clicks = { clickListeners },
                state = state,
                queue = eventQueue,
                language = { IamController.snapshot.messagesLanguage },
                consent = { AppPushService.hasConsent }
            )
        )
        e.paused = pausedValue
        engine = e
        previews = IamPreviews(
            show = { e.showPreview(it) },
            isForeground = { PushSessionManager.isForeground && AppPushService.resumedActivity != null },
            runOnMain = { main.post(it) },
            subscriptionId = { AppPushService.subscriptionId },
            isTestDevice = { IamController.snapshot.config.isTestDevice }
        )
        PushInternalHooks.add(this)
        triggers.addListener { keys -> onMain { e.onTriggersChanged(keys) } }
        IamController.addSnapshotListener { _, current -> publish(current) }
        IamController.languageListener = object : IamLanguageListener {
            override fun onLanguageChanging(change: Int) = onMain { e.onLanguageChanging(change) }
            override fun onLanguageSettled(change: Int) = onMain { e.onLanguageSettled(change) }
        }
        IamController.addConfigListener { _, _ -> publish(IamController.snapshot) }
        IamController.executor.execute { publish(IamController.snapshot) }
        eventQueue.flush()
        // The process may already be in the foreground (late initialize()).
        if (AppPushService.resumedActivity != null) onMain { e.onSessionStarted() }
        warmUpForListeners() // listeners added before initialize()
    }

    /**
     * An app with in-app listeners uses in-app messages: warm a WebView even before the backend
     * turns IAM on (or when it never sends the config), so its first message, a test preview
     * included, doesn't wait for a renderer to start. Only once initialized; the pool decides the
     * rest (never on low-RAM devices). Any thread.
     */
    fun warmUpForListeners() {
        if (engine == null || (lifecycleListeners.isEmpty() && clickListeners.isEmpty())) return
        IamWebViewPool.warmUp()
    }

    /**
     * A message from the app itself, shown as a test preview (`Debug.showInAppMessage`): no
     * triggers, audience, schedule or frequency checks, no events sent and nothing counted.
     */
    fun showLocalPreview(json: String): Boolean {
        val e = engine ?: run {
            AppPushService.log("IAM: showInAppMessage() before initialize() — nothing shown.", LogLevel.WARN)
            return false
        }
        val parsed = runCatching { IamMessageParser.parse(JSONObject(json)) }.getOrElse {
            AppPushService.log("IAM: showInAppMessage(): not a JSON object — ${it.message}", LogLevel.ERROR)
            return false
        }
        if (parsed.problems.isNotEmpty()) AppPushService.log("IAM: showInAppMessage(): ${parsed.problems.joinToString("; ")}", LogLevel.WARN)
        val message = parsed.message ?: return false
        onMain { e.showPreview(message) }
        return true
    }

    /** From the FCM service before anything else sees the push. True = it was a preview. */
    fun handlePreviewPush(data: Map<String, String>): Boolean = previews?.handlePush(data) ?: false

    /** aoa-iam: parse the messages if the file changed, then hand the snapshot to main. */
    private fun publish(snapshot: IamSnapshot) {
        val file = snapshot.messages
        if (file !== parsedFrom) {
            parsed = parseMessages(file?.json)
            parsedFrom = file
        }
        val list = parsed
        onMain { engine?.onSnapshot(snapshot, list) }
    }

    private fun parseMessages(json: JSONObject?): List<IamMessage> {
        val arr = json?.optJSONArray("messages") ?: return emptyList()
        val fileLanguage = IamMessageParser.languageOf(json)
        val out = mutableListOf<IamMessage>()
        val problems = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val result = IamMessageParser.parse(item, fileLanguage)
            problems += result.problems
            result.message?.let { out += it }
        }
        if (problems.isNotEmpty()) AppPushService.log("IAM: messages file — ${problems.joinToString("; ")}", LogLevel.WARN)
        problems.filter { IamMessageParser.NEEDS_NEWER_BRIDGE in it }.forEach {
            AppPushService.emitError(PushError(PushError.Code.IAM_UNSUPPORTED_MESSAGE, "In-app message $it"))
        }
        return out
    }

    private fun presenter(message: IamMessage, listener: IamPresenterListener, moreQueued: () -> Boolean): IamDisplay {
        val language = IamController.snapshot.messagesLanguage ?: AppPushService.language
        val effects = AndroidActionEffects(appContext, urlHandler = { result ->
            urlHandler?.handleUrl(result.toPublic()) ?: false
        })
        val p = IamPresenter(message, listener, language, moreQueued, effects)
        return object : IamDisplay {
            override fun show(activity: Activity) = p.show(activity)
            override fun dismiss(reason: IamDismissReason) = p.startDismiss(reason)
        }
    }

    // MARK: - Hooks (any thread)

    override fun onSessionStarted(startedAtMs: Long) = onMain { engine?.onSessionStarted() }
    override fun onForeground() {
        events?.flush()
        onMain {
            engine?.onForeground()
            previews?.onForeground()
        }
        previews?.checkPending()
    }
    override fun onBackground() = onMain { engine?.onBackground() }
    override fun onActivityResumed(activity: Activity) = onMain { engine?.onActivityResumed() }
    override fun onSubscriptionIdChanged(previous: String?, current: String?) {
        if (current != null) events?.flush()
    }
    override fun onUserLeft() = onMain { engine?.onUserLeft() }
    override fun onConsentChanged(granted: Boolean) {
        if (!granted) onMain { engine?.onConsentWithdrawn() }
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    private fun postDelayed(delayMs: Long, task: Runnable): Cancellable {
        main.postDelayed(task, delayMs)
        return Cancellable { main.removeCallbacks(task) }
    }

    /** Tests only. */
    internal fun resetForTests() {
        PushInternalHooks.remove(this)
        engine = null
        previews = null
        events = null
        parsed = emptyList()
        parsedFrom = null
        pausedValue = false
        urlHandler = null
        lifecycleListeners.clear()
        clickListeners.clear()
        triggers.clear()
    }
}
