package com.appsonair.apppush

import com.appsonair.apppush.iam.IamRuntime
import com.appsonair.apppush.iam.action.IamPermissionActivity

/**
 * In-app messages: HTML messages shown inside the app, created in the AppsOnAir console.
 *
 * Messages show on their own once `initialize()` ran and in-app messaging is on for the app.
 * Use triggers to show a message at a moment of your choosing, `paused` to hold them, and the
 * listeners to follow what is shown and tapped.
 */
object PushInAppMessages {

    /**
     * True holds every message: the one on screen closes ([InAppMessageDismissReason.PAUSED])
     * and the queue waits until false. Test previews still show.
     */
    @JvmStatic
    var paused: Boolean
        get() = IamRuntime.paused
        set(value) { IamRuntime.paused = value }

    /**
     * Sets a trigger for this app run (triggers are not saved). [value]: text (up to 512
     * characters), a number or a boolean. Messages whose trigger conditions now match show.
     */
    @JvmStatic
    fun addTrigger(key: String, value: Any) = IamRuntime.triggers.add(key, value)

    @JvmStatic
    fun addTriggers(triggers: Map<String, Any>) = IamRuntime.triggers.addAll(triggers)

    @JvmStatic
    fun removeTrigger(key: String) = IamRuntime.triggers.remove(key)

    @JvmStatic
    fun removeTriggers(keys: Collection<String>) = IamRuntime.triggers.removeAll(keys)

    @JvmStatic
    fun clearTriggers() = IamRuntime.triggers.clear()

    @JvmStatic
    fun addLifecycleListener(listener: IInAppMessageLifecycleListener) {
        IamRuntime.lifecycleListeners.addIfAbsent(listener)
        IamRuntime.warmUpForListeners()
    }

    @JvmStatic
    fun removeLifecycleListener(listener: IInAppMessageLifecycleListener) { IamRuntime.lifecycleListeners.remove(listener) }

    @JvmStatic
    fun addClickListener(listener: IInAppMessageClickListener) {
        IamRuntime.clickListeners.addIfAbsent(listener)
        IamRuntime.warmUpForListeners()
    }

    @JvmStatic
    fun removeClickListener(listener: IInAppMessageClickListener) { IamRuntime.clickListeners.remove(listener) }

    /** Null puts the default back: the SDK opens every URL itself. */
    @JvmStatic
    fun setUrlHandler(handler: IInAppMessageUrlHandler?) { IamRuntime.urlHandler = handler }

    /**
     * Told the result of the location permission a `LOCATION_PROMPT` asked for. The SDK never
     * reads or sends a location. Notification permission results come through
     * [PushNotifications.addPermissionObserver] as usual.
     */
    @JvmStatic
    fun setLocationPermissionListener(listener: IInAppMessageLocationPermissionListener?) {
        // The permission Activity reports on the main thread.
        IamPermissionActivity.onResult = listener?.let { l -> { granted: Boolean -> l.onLocationPermissionResult(granted) } }
    }
}
