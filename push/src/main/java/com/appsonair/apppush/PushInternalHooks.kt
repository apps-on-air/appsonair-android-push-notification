package com.appsonair.apppush

import android.app.Activity
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Signals the push core sends to in-app messaging (`com.appsonair.apppush.iam`), so IAM never
 * reaches into push internals directly and can move to its own module later (M38).
 *
 * Every method has an empty default, so a listener overrides only what it needs. Callbacks run on
 * whatever thread raised them (main, OkHttp, FCM worker): a listener hands off to its own executor
 * and never blocks. A throwing listener is logged and skipped; the others still run.
 */
internal interface PushInternalListener {
    /** A new Session started on the device (app launch, or back after more than 30 s away). */
    fun onSessionStarted(startedAtMs: Long) {}

    /** The app came to the foreground (every time, not only on a new Session). Runs after [onSessionStarted]. */
    fun onForeground() {}

    /** The app went to the background (process lifecycle stopped). Main thread. */
    fun onBackground() {}

    /** The SDK language changed through `setLanguage()`. */
    fun onLanguageChanged(language: String) {}

    /** `POST /subscriptions` answered with success; [body] is the parsed response. */
    fun onSubscriptionResponse(body: JSONObject) {}

    /** `POST /sessions` answered with success; [body] is the parsed response (same config fields, D2). */
    fun onSessionResponse(body: JSONObject) {}

    /** The stored subscription id changed: a new registration, a logout delete, or setSubscriptionId(). */
    fun onSubscriptionIdChanged(previous: String?, current: String?) {}

    /** login() linked [externalId], or logout() unlinked it (null). */
    fun onIdentityChanged(externalId: String?) {}

    /** The logged-in user left: logout(), or login() as someone else. Runs before [onIdentityChanged]. */
    fun onUserLeft() {}

    /** Whether data may be collected and shown changed: consent given or withdrawn, or no longer required. */
    fun onConsentChanged(granted: Boolean) {}

    /** [activity] is now the top resumed Activity. */
    fun onActivityResumed(activity: Activity) {}

    /** [activity] is no longer resumed (paused, finishing or destroyed). */
    fun onActivityPaused(activity: Activity) {}
}

internal object PushInternalHooks {

    private val listeners = CopyOnWriteArrayList<PushInternalListener>()

    fun add(listener: PushInternalListener) {
        listeners.addIfAbsent(listener)
    }

    fun remove(listener: PushInternalListener) {
        listeners.remove(listener)
    }

    fun sessionStarted(startedAtMs: Long) = dispatch("onSessionStarted") { it.onSessionStarted(startedAtMs) }

    fun foreground() = dispatch("onForeground") { it.onForeground() }

    fun background() = dispatch("onBackground") { it.onBackground() }

    fun languageChanged(language: String) = dispatch("onLanguageChanged") { it.onLanguageChanged(language) }

    fun subscriptionResponse(body: JSONObject) = dispatch("onSubscriptionResponse") { it.onSubscriptionResponse(body) }

    fun sessionResponse(body: JSONObject) = dispatch("onSessionResponse") { it.onSessionResponse(body) }

    fun subscriptionIdChanged(previous: String?, current: String?) {
        if (previous == current) return
        dispatch("onSubscriptionIdChanged") { it.onSubscriptionIdChanged(previous, current) }
    }

    fun identityChanged(externalId: String?) = dispatch("onIdentityChanged") { it.onIdentityChanged(externalId) }

    fun userLeft() = dispatch("onUserLeft") { it.onUserLeft() }

    fun consentChanged(granted: Boolean) = dispatch("onConsentChanged") { it.onConsentChanged(granted) }

    fun activityResumed(activity: Activity) = dispatch("onActivityResumed") { it.onActivityResumed(activity) }

    fun activityPaused(activity: Activity) = dispatch("onActivityPaused") { it.onActivityPaused(activity) }

    private inline fun dispatch(name: String, call: (PushInternalListener) -> Unit) {
        for (listener in listeners) {
            try {
                call(listener)
            } catch (t: Throwable) {
                AppPushService.log("Internal hook $name threw — skipped.", LogLevel.ERROR, t)
            }
        }
    }
}
