package com.appsonair.apppush.iam.action

import android.net.Uri
import com.appsonair.apppush.iam.model.IamAction
import com.appsonair.apppush.iam.model.IamActionType
import com.appsonair.apppush.iam.model.IamLayout
import com.appsonair.apppush.iam.model.IamLocationPrecision
import com.appsonair.apppush.iam.model.IamMessage
import com.appsonair.apppush.iam.model.IamStyle
import com.appsonair.apppush.iam.model.IamUrlTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A7: what a tap does, and in which order (SDK scope §12, master §8.9). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class IamActionExecutorTest {

    private val log = mutableListOf<String>()
    private var now = 10_000L
    private var busy = false

    private val host = object : IamActionHost {
        override val isBusy get() = busy
        override fun startDismiss(reason: IamDismissReason) { log += "dismiss:$reason" }
        override fun goToPage(pageId: String) { log += "page:$pageId" }
        override fun nextPage() { log += "next" }
        override fun recordClick(result: IamClickResult) { log += "record:${result.actionId}" }
        override fun notifyClick(result: IamClickResult) { log += "notify:${result.actionId}:${result.closingMessage}" }
        override fun reportError(code: IamErrorCode, message: String) { log += "error:$code" }
    }

    private var appTakesUrl = false
    private var customTabs = true
    private var hostAppOpens = true
    private var browserOpens = true
    private var locationDeclared = true

    private val effects = object : IamActionEffects {
        override fun handleUrl(result: IamClickResult): Boolean { log += "handler"; return appTakesUrl }
        override fun openInBrowser(uri: Uri): Boolean { log += "browser:$uri"; return browserOpens }
        override fun openInCustomTab(uri: Uri): Boolean { log += "tab:$uri"; return customTabs }
        override fun openInHostApp(uri: Uri): Boolean { log += "app:$uri"; return hostAppOpens }
        override fun requestPushPermission() { log += "push-prompt" }
        override fun requestLocationPermission(precision: IamLocationPrecision): Boolean { log += "location:$precision"; return locationDeclared }
    }

    private fun executor(vararg actions: IamAction) = IamActionExecutor(
        IamMessage("m", IamLayout.MODAL, IamStyle(), "<p/>", listOf("p1", "p2"), actions.associateBy { it.id }),
        host, effects
    ) { now }

    @Test
    fun inputs_reachTheAppsClickResult() {
        var seen: IamClickResult? = null
        val listening = object : IamActionHost by host {
            override fun notifyClick(result: IamClickResult) { seen = result }
        }
        val action = IamAction("send", IamActionType.CUSTOM, name = "feedback")
        IamActionExecutor(
            IamMessage("m", IamLayout.MODAL, IamStyle(), "<p/>", emptyList(), mapOf("send" to action)), listening, effects
        ) { now }.onAction("send", "bad", mapOf("comment" to "Too slow"))
        assertEquals(mapOf("comment" to "Too slow"), seen!!.inputs)
    }

    @Test
    fun close_recordsThenNotifiesThenDismisses() {
        executor(IamAction("x", IamActionType.CLOSE, close = false)).onAction("x", "p1")
        assertEquals(listOf("record:x", "notify:x:true", "dismiss:ACTION"), log)
    }

    @Test
    fun unknownAction_isRejected_andNothingHappens() {
        executor(IamAction("x", IamActionType.CLOSE)).onAction("nope", null)
        assertEquals(listOf("error:IAM_ACTION_REJECTED"), log)
    }

    @Test
    fun tapsDuringDismissOrWithin500ms_areIgnored() {
        val ex = executor(IamAction("c", IamActionType.CUSTOM, close = false, name = "n"))
        busy = true
        ex.onAction("c", null)
        assertEquals(emptyList<String>(), log)
        busy = false
        ex.onAction("c", null)
        now += 499
        ex.onAction("c", null)
        now += 1
        ex.onAction("c", null)
        assertEquals(listOf("record:c", "notify:c:false", "record:c", "notify:c:false"), log)
    }

    @Test
    fun openUrl_inApp_triesTheHandler_thenCustomTab_thenBrowser() {
        val ex = executor(IamAction("u", IamActionType.OPEN_URL, url = "https://e.com", target = IamUrlTarget.IN_APP))
        customTabs = false
        ex.onAction("u", null)
        assertEquals(
            listOf("record:u", "notify:u:true", "dismiss:ACTION", "handler", "tab:https://e.com", "browser:https://e.com"),
            log
        )
    }

    @Test
    fun openUrl_takenByTheApp_opensNothing() {
        appTakesUrl = true
        executor(IamAction("u", IamActionType.OPEN_URL, url = "https://e.com")).onAction("u", null)
        assertEquals(listOf("record:u", "notify:u:true", "dismiss:ACTION", "handler"), log)
    }

    @Test
    fun blockedUrl_isRejected_butTheMessageStillCloses() {
        executor(IamAction("u", IamActionType.OPEN_URL, url = "javascript:alert(1)")).onAction("u", null)
        assertEquals(listOf("record:u", "notify:u:true", "dismiss:ACTION", "error:IAM_ACTION_REJECTED"), log)
    }

    @Test
    fun deepLink_staysInTheHostApp_neverFallsBackToTheBrowser() {
        hostAppOpens = false
        executor(IamAction("d", IamActionType.DEEP_LINK, url = "https://e.com/p")).onAction("d", null)
        assertEquals(listOf("app:https://e.com/p", "error:IAM_ACTION_REJECTED"), log.takeLast(2))
        assertTrue(log.none { it.startsWith("browser:") })

        log.clear(); now += 1000
        executor(IamAction("d", IamActionType.DEEP_LINK, url = "myapp://p")).onAction("d", null)
        assertEquals(listOf("app:myapp://p", "error:IAM_ACTION_REJECTED"), log.takeLast(2))
    }

    @Test
    fun pageActions_moveThePage_withoutClosing() {
        val ex = executor(
            IamAction("n", IamActionType.NEXT_PAGE, close = false),
            IamAction("g", IamActionType.GO_TO_PAGE, pageId = "p2", close = false),
            IamAction("bad", IamActionType.GO_TO_PAGE, pageId = "p9", close = false)
        )
        ex.onAction("n", "p1"); now += 1000
        ex.onAction("g", "p1"); now += 1000
        ex.onAction("bad", "p2")
        assertEquals(listOf("next", "page:p2", "error:IAM_ACTION_REJECTED"), log.filterNot { it.startsWith("record") || it.startsWith("notify") })
    }

    @Test
    fun prompts_runAfterTheDismissStarted() {
        val ex = executor(
            IamAction("p", IamActionType.PUSH_PROMPT),
            IamAction("l", IamActionType.LOCATION_PROMPT, precision = IamLocationPrecision.PRECISE)
        )
        ex.onAction("p", null)
        assertEquals(listOf("dismiss:ACTION", "push-prompt"), log.takeLast(2))
        log.clear(); now += 1000
        locationDeclared = false
        ex.onAction("l", null)
        assertEquals(listOf("dismiss:ACTION", "location:PRECISE", "error:IAM_ACTION_REJECTED"), log.takeLast(3))
    }

    @Test
    fun custom_passesNameAndData() {
        var seen: IamClickResult? = null
        val ex = IamActionExecutor(
            IamMessage("m", IamLayout.MODAL, IamStyle(), "<p/>", emptyList(),
                mapOf("c" to IamAction("c", IamActionType.CUSTOM, close = false, name = "upgrade", data = mapOf("plan" to "pro")))),
            object : IamActionHost by host { override fun notifyClick(result: IamClickResult) { seen = result } },
            effects
        ) { now }
        ex.onAction("c", "p1")
        assertEquals("upgrade", seen!!.customName)
        assertEquals(mapOf("plan" to "pro"), seen!!.customData)
        assertEquals("p1", seen!!.pageId)
        assertEquals(false, seen!!.closingMessage)
    }
}
