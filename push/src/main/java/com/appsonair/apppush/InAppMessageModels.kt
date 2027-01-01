package com.appsonair.apppush

/** An in-app message as the app sees it. */
data class InAppMessage(val messageId: String)

/** What an action in an in-app message does. */
enum class InAppMessageActionType { CLOSE, OPEN_URL, DEEP_LINK, PUSH_PROMPT, LOCATION_PROMPT, NEXT_PAGE, GO_TO_PAGE, CUSTOM }

/** Where an `OPEN_URL` action opens. */
enum class InAppMessageUrlTarget { BROWSER, IN_APP }

/** Why an in-app message closed. */
enum class InAppMessageDismissReason { ACTION, CLOSE_BUTTON, SWIPE, BACKDROP, BACK_BUTTON, AUTO, PAUSED, EXPIRED, SYSTEM }

/** What the user tapped in an in-app message. */
data class InAppMessageClickResult(
    /** The action's id from the message. Never null. */
    val actionId: String,
    val actionType: InAppMessageActionType,
    /** `OPEN_URL` / `DEEP_LINK` only. */
    val url: String?,
    /** `OPEN_URL` only. */
    val urlTarget: InAppMessageUrlTarget?,
    /** The page the tap happened on, for multi-page messages. */
    val pageId: String?,
    /** `CUSTOM` only: the name set in the console. */
    val customName: String?,
    /** `CUSTOM` only: the additional data set in the console (text, numbers, booleans). */
    val customData: Map<String, Any>,
    /** The message closes because of this tap. */
    val closingMessage: Boolean,
    /**
     * What the user filled in, by the field's `data-aoa-input` name. Empty when nothing was.
     * Only your app gets it: the SDK does not send it to AppsOnAir.
     */
    val inputs: Map<String, String> = emptyMap()
)

data class InAppMessageClickEvent(val message: InAppMessage, val result: InAppMessageClickResult)

/**
 * The message is laid out and about to appear. [preventDefault] keeps it from showing: it is then
 * skipped for the rest of the session and counts nothing.
 */
class InAppMessageWillDisplayEvent(val message: InAppMessage) {
    private var prevented = false
    val isPreventDefault: Boolean get() = prevented
    /** Call it before `onWillDisplay` returns; later calls have no effect. */
    fun preventDefault() { prevented = true }
}
class InAppMessageDidDisplayEvent(val message: InAppMessage)
class InAppMessageWillDismissEvent(val message: InAppMessage, val reason: InAppMessageDismissReason)
class InAppMessageDidDismissEvent(val message: InAppMessage, val reason: InAppMessageDismissReason)

/** In-app message lifecycle, on the main thread. Override what you need. */
interface IInAppMessageLifecycleListener {
    /** The message is laid out and about to appear. Call `event.preventDefault()` to keep it from showing. */
    fun onWillDisplay(event: InAppMessageWillDisplayEvent) {}
    /** The message is on screen. */
    fun onDidDisplay(event: InAppMessageDidDisplayEvent) {}
    fun onWillDismiss(event: InAppMessageWillDismissEvent) {}
    /** The message is gone from the screen. */
    fun onDidDismiss(event: InAppMessageDidDismissEvent) {}
}

/** Taps on in-app message actions, on the main thread, before the action runs. */
fun interface IInAppMessageClickListener {
    fun onClick(event: InAppMessageClickEvent)
}

/**
 * Decides who opens the URL of an `OPEN_URL` or `DEEP_LINK` action. Return true when the app
 * handled it: the SDK then opens nothing. Main thread; keep it quick.
 */
fun interface IInAppMessageUrlHandler {
    fun handleUrl(result: InAppMessageClickResult): Boolean
}

/** Result of the location permission asked by a `LOCATION_PROMPT` action. */
fun interface IInAppMessageLocationPermissionHandler {
    fun onLocationPermissionResult(granted: Boolean)
}
