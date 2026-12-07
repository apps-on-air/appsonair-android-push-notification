package com.appsonair.apppush.iam

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.appsonair.apppush.AppPushService
import com.appsonair.apppush.PushInternalHooks
import com.appsonair.apppush.PushInternalListener
import com.appsonair.apppush.iam.container.IamPresenter
import com.appsonair.apppush.iam.model.IamMessage
import com.appsonair.apppush.iam.model.IamMessageParser
import com.appsonair.apppush.iam.queue.BasicEligibility
import com.appsonair.apppush.iam.queue.IamDisplay
import com.appsonair.apppush.iam.queue.IamDisplayEngine
import com.appsonair.apppush.iam.queue.IamDisplayState
import com.appsonair.apppush.iam.queue.IamStartCheck
import com.appsonair.apppush.iam.render.Cancellable
import com.appsonair.apppush.iam.render.IamWebViewPool
import com.appsonair.apppush.iam.trigger.IamTriggerStore
import com.appsonair.apppush.services.PushApiService
import org.json.JSONObject

/**
 * Connects the display side of IAM to the push core and the controller: hooks and controller
 * events, from whatever thread they come, are handed to [IamDisplayEngine] on the main thread.
 * Messages are parsed on the `aoa-iam` executor when the files change, never on main.
 */
internal object IamRuntime : PushInternalListener {

    val triggers = IamTriggerStore()

    @Volatile var engine: IamDisplayEngine? = null
        private set

    private val main by lazy { Handler(Looper.getMainLooper()) }
    @Volatile private var parsed: List<IamMessage> = emptyList()
    @Volatile private var parsedFrom: CachedCdnFile? = null

    fun start(context: Context, appId: String) {
        if (engine != null) return
        val app = context.applicationContext
        val state = IamDisplayState(IamConfigStore.dir(app))
        val startCheck = appId.takeIf { it.isNotBlank() }?.let {
            IamStartCheck(IamController.transport ?: OkHttpCdnTransport(PushApiService.client), it, IamController.ioExecutor)
        }
        val e = IamDisplayEngine(
            triggers = triggers,
            state = state,
            eligibility = BasicEligibility(state) { AppPushService.hasConsent },
            displayFactory = { message, listener, moreQueued -> presenter(message, listener, moreQueued) },
            resumedActivity = { AppPushService.resumedActivity },
            schedule = ::postDelayed,
            uptime = { SystemClock.uptimeMillis() },
            wallClock = { System.currentTimeMillis() },
            startCheck = startCheck?.let { check -> { snapshot, done -> check.run(snapshot, done) } },
            requestMessagesRefresh = { IamController.refreshMessages("newer file at start_at") },
            warmUp = { IamWebViewPool.warmUp() }
        )
        engine = e
        PushInternalHooks.add(this)
        triggers.addListener { keys -> onMain { e.onTriggersChanged(keys) } }
        IamController.addSnapshotListener { _, current -> publish(current) }
        IamController.addConfigListener { _, _ -> publish(IamController.snapshot) }
        IamController.executor.execute { publish(IamController.snapshot) }
        // The process may already be in the foreground (late initialize()).
        if (AppPushService.resumedActivity != null) onMain { e.onSessionStarted() }
    }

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
        val out = mutableListOf<IamMessage>()
        val problems = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val result = IamMessageParser.parse(item)
            problems += result.problems
            result.message?.let { out += it }
        }
        if (problems.isNotEmpty()) {
            AppPushService.log("IAM: messages file — ${problems.joinToString("; ")}", com.appsonair.apppush.LogLevel.WARN)
        }
        return out
    }

    private fun presenter(message: IamMessage, listener: com.appsonair.apppush.iam.container.IamPresenterListener, moreQueued: () -> Boolean): IamDisplay {
        val language = parsedLanguage()
        val p = IamPresenter(message, listener, language, moreQueued)
        return object : IamDisplay {
            override fun show(activity: Activity) = p.show(activity)
            override fun dismiss(reason: com.appsonair.apppush.iam.action.IamDismissReason) = p.startDismiss(reason)
        }
    }

    private fun parsedLanguage(): String =
        IamController.snapshot.messagesLanguage ?: AppPushService.language

    // MARK: - Hooks (any thread)

    override fun onSessionStarted(startedAtMs: Long) = onMain { engine?.onSessionStarted() }
    override fun onForeground() = onMain { engine?.onForeground() }
    override fun onBackground() = onMain { engine?.onBackground() }
    override fun onActivityResumed(activity: Activity) = onMain { engine?.onActivityResumed() }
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
        parsed = emptyList()
        parsedFrom = null
        triggers.clear()
    }
}
