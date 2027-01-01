package com.appsonair.apppush.iam.action

import android.net.Uri
import com.appsonair.apppush.AppPushService
import com.appsonair.apppush.LogLevel
import com.appsonair.apppush.iam.model.IamAction
import com.appsonair.apppush.iam.model.IamActionType
import com.appsonair.apppush.iam.model.IamLocationPrecision
import com.appsonair.apppush.iam.model.IamMessage
import com.appsonair.apppush.iam.model.IamUrlTarget

/** Why a message closed (§8.3). */
internal enum class IamDismissReason { ACTION, CLOSE_BUTTON, SWIPE, BACKDROP, BACK_BUTTON, AUTO, PAUSED, EXPIRED, SYSTEM }

/** IAM errors reported to the app (§8.3). */
internal enum class IamErrorCode { IAM_FETCH_FAILED, IAM_RENDER_TIMEOUT, IAM_RENDER_FAILED, IAM_ACTION_REJECTED, IAM_UNSUPPORTED_MESSAGE }

/** What the app's click listener receives (§8.3). Becomes public with the facade (A8). */
internal data class IamClickResult(
    val messageId: String,
    val actionId: String,
    val actionType: IamActionType,
    val url: String?,
    val urlTarget: IamUrlTarget?,
    val pageId: String?,
    val customName: String?,
    val customData: Map<String, Any>,
    val closingMessage: Boolean,
    /** What the user typed. Personal: for the app's listener only, never in events or logs. */
    val inputs: Map<String, String> = emptyMap()
)

/** The message being shown, as the executor sees it. Implemented by the presenter. */
internal interface IamActionHost {
    /** A dismiss is running, or the user is dragging the banner. */
    val isBusy: Boolean
    fun startDismiss(reason: IamDismissReason)
    fun goToPage(pageId: String)
    fun nextPage()
    /** Queue the CLICK event (A8). Called before anything can leave the app. */
    fun recordClick(result: IamClickResult)
    /** The app's click listeners, main thread (A8). */
    fun notifyClick(result: IamClickResult)
    fun reportError(code: IamErrorCode, message: String)
}

/** What a tap may do outside the message. Implemented by [AndroidActionEffects]; faked in tests. */
internal interface IamActionEffects {
    /** The app's URL handler (A8). True = the app took it, the SDK opens nothing. */
    fun handleUrl(result: IamClickResult): Boolean
    fun openInBrowser(uri: Uri): Boolean
    /** Custom Tabs; false when the host app doesn't ship androidx.browser. */
    fun openInCustomTab(uri: Uri): Boolean
    /** Only activities of the host app may answer. False when none does. */
    fun openInHostApp(uri: Uri): Boolean
    /** Runs once the dismiss has started, on the next resumed Activity. */
    fun requestPushPermission()
    /** False when the host manifest doesn't declare the permission (the SDK never adds it). */
    fun requestLocationPermission(precision: IamLocationPrecision): Boolean
}

/**
 * Runs one tap (SDK scope §12, master §8.9):
 *
 * 1. Ignore it during a dismiss or drag, or within 500 ms of the previous tap.
 * 2. Look up the id in the message's `actions[]`; unknown → IAM_ACTION_REJECTED, nothing happens.
 * 3. Record the CLICK, then call the app's click listeners.
 * 4. Start the dismiss if the action closes (`CLOSE` always does).
 * 5. Run the type. A bad URL is rejected, but the message still closes if the action said so.
 *
 * Main thread only.
 */
internal class IamActionExecutor(
    private val message: IamMessage,
    private val host: IamActionHost,
    private val effects: IamActionEffects,
    private val clock: () -> Long
) {
    private var lastTapAt: Long? = null

    fun onAction(actionId: String, pageId: String?, inputs: Map<String, String> = emptyMap()) {
        val now = clock()
        if (host.isBusy) return debug("tap on $actionId ignored — closing")
        lastTapAt?.let { if (now - it < TAP_GAP_MS) return debug("tap on $actionId ignored — within ${TAP_GAP_MS}ms of the last") }
        lastTapAt = now

        val action = message.actions[actionId] ?: run {
            reject("action \"$actionId\" is not in this message's actions")
            return
        }
        val closes = action.close || action.type == IamActionType.CLOSE
        val result = IamClickResult(
            messageId = message.id,
            actionId = action.id,
            actionType = action.type,
            url = action.url,
            urlTarget = if (action.type == IamActionType.OPEN_URL) action.target else null,
            pageId = pageId,
            customName = action.name,
            customData = action.data,
            closingMessage = closes,
            inputs = inputs
        )
        host.recordClick(result)
        host.notifyClick(result)
        if (closes) host.startDismiss(IamDismissReason.ACTION)
        run(action, result)
    }

    private fun run(action: IamAction, result: IamClickResult) {
        when (action.type) {
            IamActionType.CLOSE, IamActionType.CUSTOM -> Unit
            IamActionType.NEXT_PAGE -> host.nextPage()
            IamActionType.GO_TO_PAGE -> {
                val page = action.pageId!!
                if (message.pages.isNotEmpty() && page !in message.pages) reject("page \"$page\" is not in this message")
                else host.goToPage(page)
            }
            IamActionType.PUSH_PROMPT -> effects.requestPushPermission()
            IamActionType.LOCATION_PROMPT -> if (!effects.requestLocationPermission(action.precision)) {
                reject("location prompt: the app does not declare the location permission")
            }
            IamActionType.OPEN_URL -> openUrl(action, result)
            IamActionType.DEEP_LINK -> openDeepLink(action, result)
        }
    }

    private fun openUrl(action: IamAction, result: IamClickResult) {
        val uri = allowedUri(action) ?: return
        if (effects.handleUrl(result)) return
        val opened = when (action.target) {
            IamUrlTarget.IN_APP -> effects.openInCustomTab(uri) || effects.openInBrowser(uri)
            IamUrlTarget.BROWSER -> effects.openInBrowser(uri)
        }
        if (!opened) reject("no app can open the url")
    }

    private fun openDeepLink(action: IamAction, result: IamClickResult) {
        val uri = allowedUri(action) ?: return
        if (effects.handleUrl(result)) return
        // Deep links stay inside the host app (§4.3, §8.12): no browser fallback.
        if (effects.openInHostApp(uri)) return
        reject("the app has no screen for this deep link")
    }

    private fun allowedUri(action: IamAction): Uri? =
        when (val check = IamUrlRules.check(action.type, action.url)) {
            is IamUrlRules.Check.Allowed -> {
                if (check.uri.scheme.equals("http", ignoreCase = true)) {
                    AppPushService.log("IAM: action ${action.id} opens a plain http url.", LogLevel.WARN)
                }
                check.uri
            }
            is IamUrlRules.Check.Rejected -> { reject("action ${action.id}: ${check.reason}"); null }
        }

    private fun reject(reason: String) {
        AppPushService.log("IAM: action rejected — $reason (message ${message.id}).", LogLevel.WARN)
        host.reportError(IamErrorCode.IAM_ACTION_REJECTED, reason)
    }

    private fun debug(text: String) = AppPushService.log("IAM: $text", LogLevel.DEBUG)

    companion object {
        const val TAP_GAP_MS = 500L
    }
}
