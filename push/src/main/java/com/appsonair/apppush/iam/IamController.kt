package com.appsonair.apppush.iam

import android.content.Context
import com.appsonair.apppush.AppPushService
import com.appsonair.apppush.LogLevel
import com.appsonair.apppush.PushInternalHooks
import com.appsonair.apppush.PushInternalListener
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * Receives an applied Subscription config. Later parts of IAM (CDN refresh, triggers, queue,
 * presenter) register here to act on the IAM on/off switch.
 */
internal fun interface IamConfigListener {
    /**
     * [current] replaced [previous]. Runs on the `aoa-iam` executor. [previous] is the config
     * before this one, which is the never-received default on a first install.
     */
    fun onConfigApplied(previous: IamSubscriptionConfig, current: IamSubscriptionConfig)
}

/**
 * Owns in-app messaging state. Every state change runs on one serial executor (`aoa-iam`), and
 * the current config is an immutable value swapped through a volatile field, so readers on any
 * thread see one whole config (§8.4).
 *
 * A2 scope: load the saved config on start, apply each Subscription response, and report IAM
 * on/off transitions. CDN refresh (A3), eligibility (A4), triggers and queue (A5) and the
 * presenter (A6/A7) hang off [IamConfigListener].
 */
internal object IamController : PushInternalListener {

    /** The config in force. Never-received default (IAM off) until one is loaded or received. */
    @Volatile var config: IamSubscriptionConfig = IamSubscriptionConfig()
        private set

    /** Test seams. */
    internal var executor: Executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "aoa-iam").apply { isDaemon = true }
    }
    internal var clock: () -> Long = { System.currentTimeMillis() }

    private val listeners = CopyOnWriteArrayList<IamConfigListener>()
    private var store: IamConfigStore? = null
    @Volatile private var started = false

    fun addConfigListener(listener: IamConfigListener) { listeners.addIfAbsent(listener) }
    fun removeConfigListener(listener: IamConfigListener) { listeners.remove(listener) }

    /**
     * Called from `AppPushService.initialize()`, before registration. Loads the saved config so
     * a slow or failed Subscription call never delays the first message (cold start, §8.4).
     */
    fun start(context: Context, appId: String) {
        synchronized(this) {
            if (started) return
            started = true
        }
        val store = IamConfigStore(context.applicationContext, appId).also { this.store = it }
        PushInternalHooks.add(this)
        executor.execute {
            val saved = store.load() ?: return@execute
            val previous = config
            config = saved
            AppPushService.log(
                "IAM: saved config loaded. enabled=${saved.isIAMEnabled} cdnDomains=${saved.cdnDomains}",
                LogLevel.DEBUG
            )
            notifyApplied(previous, saved)
        }
    }

    override fun onSubscriptionResponse(body: JSONObject) {
        if (!started) return
        executor.execute { apply(body) }
    }

    private fun apply(body: JSONObject) {
        val previous = config
        val result = SubscriptionConfigParser.parse(body, previous, clock())
        if (result.warnings.isNotEmpty()) {
            AppPushService.log(
                "IAM: Subscription response fields kept at their last value — ${result.warnings.joinToString("; ")}",
                LogLevel.WARN
            )
        }
        val next = result.config
        // Used for this run even if the write fails; the next response tries the write again.
        store?.save(next)
        config = next

        when {
            previous.isIAMEnabled && !next.isIAMEnabled ->
                AppPushService.log("IAM: turned off for this app — nothing will be shown.", LogLevel.INFO)
            !previous.isIAMEnabled && next.isIAMEnabled ->
                AppPushService.log("IAM: turned on. cdnDomains=${next.cdnDomains}", LogLevel.INFO)
            else ->
                AppPushService.log("IAM: config applied. enabled=${next.isIAMEnabled}", LogLevel.DEBUG)
        }
        notifyApplied(previous, next)
    }

    private fun notifyApplied(previous: IamSubscriptionConfig, current: IamSubscriptionConfig) {
        for (listener in listeners) {
            try {
                listener.onConfigApplied(previous, current)
            } catch (t: Throwable) {
                AppPushService.log("IAM: config listener threw — skipped.", LogLevel.ERROR, t)
            }
        }
    }

    /** Puts the controller back to its first-launch state. Tests only. */
    internal fun resetForTests() {
        PushInternalHooks.remove(this)
        listeners.clear()
        store = null
        config = IamSubscriptionConfig()
        started = false
    }
}
