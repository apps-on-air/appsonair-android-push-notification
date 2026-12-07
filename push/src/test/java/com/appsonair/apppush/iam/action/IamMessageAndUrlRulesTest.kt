package com.appsonair.apppush.iam.action

import com.appsonair.apppush.iam.model.IamActionType
import com.appsonair.apppush.iam.model.IamAnimation
import com.appsonair.apppush.iam.model.IamLayout
import com.appsonair.apppush.iam.model.IamLocationPrecision
import com.appsonair.apppush.iam.model.IamMessageParser
import com.appsonair.apppush.iam.model.IamUrlTarget
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A7: URL rules (§4.3) and reading a message's container and action settings (§4.5). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class IamMessageAndUrlRulesTest {

    private fun allowed(type: IamActionType, url: String?) = IamUrlRules.check(type, url) is IamUrlRules.Check.Allowed

    // MARK: - URL rules

    @Test
    fun openUrl_allowsWebMailAndPhoneOnly() {
        assertTrue(allowed(IamActionType.OPEN_URL, "https://example.com/a?b=c"))
        assertTrue(allowed(IamActionType.OPEN_URL, "http://example.com"))
        assertTrue(allowed(IamActionType.OPEN_URL, "mailto:a@example.com"))
        assertTrue(allowed(IamActionType.OPEN_URL, "tel:+15551234"))
        assertFalse(allowed(IamActionType.OPEN_URL, "myapp://home"))
        assertFalse(allowed(IamActionType.OPEN_URL, "https:///nohost"))
    }

    @Test
    fun blockedSchemes_areRejectedForEveryType_inAnyCase() {
        val urls = listOf(
            "javascript:alert(1)", "JavaScript:alert(1)", "data:text/html,x", "file:///sdcard/x",
            "content://x/y", "intent://x#Intent;end", "about:blank", "blob:https://x/y", "vbscript:x", "android-app://x"
        )
        for (url in urls) {
            assertFalse(url, allowed(IamActionType.OPEN_URL, url))
            assertFalse(url, allowed(IamActionType.DEEP_LINK, url))
        }
    }

    @Test
    fun deepLink_allowsAppSchemesAndHttps() {
        assertTrue(allowed(IamActionType.DEEP_LINK, "myapp://product/42"))
        assertTrue(allowed(IamActionType.DEEP_LINK, "https://example.com/product/42"))
        assertFalse(allowed(IamActionType.DEEP_LINK, "no-scheme-here"))
    }

    @Test
    fun lengthSpacesAndEmpty_areRejected() {
        assertTrue(allowed(IamActionType.OPEN_URL, "https://e.com/" + "a".repeat(IamUrlRules.MAX_LENGTH - 14)))
        assertFalse(allowed(IamActionType.OPEN_URL, "https://e.com/" + "a".repeat(IamUrlRules.MAX_LENGTH)))
        assertFalse(allowed(IamActionType.OPEN_URL, "https://e.com/a b"))
        assertFalse(allowed(IamActionType.OPEN_URL, "https://e.com/\na"))
        assertFalse(allowed(IamActionType.OPEN_URL, ""))
        assertFalse(allowed(IamActionType.OPEN_URL, null))
        assertFalse(allowed(IamActionType.CLOSE, "https://e.com"))
    }

    // MARK: - Message parsing

    private fun message(vararg actions: JSONObject, style: JSONObject? = null, layout: String = "MODAL") = JSONObject()
        .put("id", "m1").put("layout", layout).put("html", "<p>hi</p>")
        .put("pages", JSONArray().put(JSONObject().put("id", "p1")).put(JSONObject().put("id", "p2")))
        .put("actions", JSONArray(actions.toList()))
        .apply { style?.let { put("style", it) } }

    private fun action(id: String, type: String) = JSONObject().put("id", id).put("type", type)

    @Test
    fun parse_readsLayoutStyleAndPages() {
        val style = JSONObject().put("dismissible", false).put("auto_dismiss_seconds", 8)
            .put("animation", "FADE").put("overlay_color", "#00000080")
        val m = IamMessageParser.parse(message(style = style)).message!!
        assertEquals(IamLayout.MODAL, m.layout)
        assertFalse(m.style.dismissible)
        assertEquals(8, m.style.autoDismissSeconds)
        assertEquals(IamAnimation.FADE, m.style.animation)
        assertEquals(0x80000000.toInt(), m.style.overlayColor)
        assertEquals(listOf("p1", "p2"), m.pages)
    }

    @Test
    fun parse_customHtmlFollowsDisplayPosition() {
        val m = IamMessageParser.parse(message(layout = "HTML", style = JSONObject().put("display_position", "BANNER_TOP"))).message!!
        assertEquals(IamLayout.BANNER_TOP, m.position)
        val fallback = IamMessageParser.parse(message(layout = "HTML")).message!!
        assertEquals(IamLayout.MODAL, fallback.position)
    }

    @Test
    fun parse_rejectsWhatCannotBeShown() {
        assertNull(IamMessageParser.parse(JSONObject().put("layout", "MODAL").put("html", "x")).message)
        assertNull(IamMessageParser.parse(message(layout = "SIDEBAR")).message)
        assertNull(IamMessageParser.parse(message().put("html", "x".repeat(IamMessageParser.MAX_HTML_BYTES + 1))).message)
        assertNull(IamMessageParser.parse(message().put("min_bridge_version", 2)).message)
    }

    @Test
    fun parse_pageActionsNeverClose_promptsAlwaysClose() {
        val m = IamMessageParser.parse(message(
            action("next", "NEXT_PAGE").put("close", true),
            action("go", "GO_TO_PAGE").put("page_id", "p2"),
            action("push", "PUSH_PROMPT").put("close", false),
            action("loc", "LOCATION_PROMPT").put("precision", "PRECISE"),
            action("keep", "OPEN_URL").put("url", "https://e.com").put("close", false).put("target", "IN_APP")
        )).message!!
        assertFalse(m.actions.getValue("next").close)
        assertFalse(m.actions.getValue("go").close)
        assertTrue(m.actions.getValue("push").close)
        assertTrue(m.actions.getValue("loc").close)
        assertEquals(IamLocationPrecision.PRECISE, m.actions.getValue("loc").precision)
        assertFalse(m.actions.getValue("keep").close)
        assertEquals(IamUrlTarget.IN_APP, m.actions.getValue("keep").target)
    }

    @Test
    fun parse_dropsBadActions_keepsTheRest() {
        val result = IamMessageParser.parse(message(
            action("ok", "CLOSE"),
            action("nourl", "OPEN_URL"),
            action("nopage", "GO_TO_PAGE"),
            action("noname", "CUSTOM"),
            action("weird", "TELEPORT"),
            action("ok", "CUSTOM").put("name", "dup")
        ))
        assertEquals(setOf("ok"), result.message!!.actions.keys)
        assertEquals(IamActionType.CLOSE, result.message!!.actions.getValue("ok").type)
        assertTrue(result.problems.size >= 5)
    }

    @Test
    fun parse_customData_followsTheLimits() {
        fun data(json: JSONObject) = IamMessageParser.parse(
            message(action("c", "CUSTOM").put("name", "n").put("data", json))
        ).message!!.actions.getValue("c").data

        assertEquals(mapOf("plan" to "pro", "n" to 3L, "ok" to true, "f" to 1.5), data(
            JSONObject().put("plan", "pro").put("n", 3).put("ok", true).put("f", 1.5)
        ))
        assertTrue(data(JSONObject().put("aoa_x", 1)).isEmpty())
        assertTrue(data(JSONObject().put("nested", JSONObject())).isEmpty())
        assertTrue(data(JSONObject().apply { repeat(11) { put("k$it", it) } }).isEmpty())
        assertTrue(data(JSONObject().put("long", "x".repeat(513))).isEmpty())
    }

    @Test
    fun cssColor_alphaComesLast() {
        assertEquals(0xFFFF0000.toInt(), IamMessageParser.parseCssColor("#f00"))
        assertEquals(0x80112233.toInt(), IamMessageParser.parseCssColor("#11223380"))
        assertNotNull(IamMessageParser.parseCssColor("#112233"))
        assertNull(IamMessageParser.parseCssColor("red"))
        assertNull(IamMessageParser.parseCssColor("#12345"))
    }
}
