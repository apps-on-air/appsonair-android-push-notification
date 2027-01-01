package com.appsonair.apppush.iam.render

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A6: bridge envelope checks (§5.3) and the document the WebView loads (§5.2). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BridgeAndDocumentTest {

    private fun env(type: String, payload: Any? = JSONObject(), v: Any = 1) =
        JSONObject().put("v", v).put("id", "j-1").put("type", type).put("ts", 1L)
            .apply { if (payload != null) put("payload", payload) }.toString()

    private fun ok(raw: String) = (BridgeProtocol.parse(raw) as BridgeProtocol.Parsed.Ok).message
    private fun rejected(raw: String?) = BridgeProtocol.parse(raw) is BridgeProtocol.Parsed.Rejected

    // MARK: - Page → SDK

    @Test
    fun rendered_readsHeightPagesAndFeatures() {
        val m = ok(env("rendered", JSONObject("""{"height":311.2,"page_id":"p1","pages":["p1","p2"],"features":["go_to_page"]}""")))
        assertEquals(BridgeMessage.Rendered(312, "p1", listOf("p1", "p2"), listOf("go_to_page")), m)
    }

    @Test
    fun everyType_parses() {
        assertEquals(BridgeMessage.Resize(40), ok(env("resize", JSONObject().put("height", 40))))
        assertEquals(BridgeMessage.Action("shop", "p1"), ok(env("action", JSONObject().put("action_id", "shop").put("page_id", "p1"))))
        assertEquals(BridgeMessage.PageView("p2"), ok(env("page_view", JSONObject().put("page_id", "p2"))))
        assertEquals(BridgeMessage.Close, ok(env("close", JSONObject().put("reason", "CLOSE_BUTTON"))))
        assertEquals(BridgeMessage.Error("img", true), ok(env("error", JSONObject().put("message", "img").put("fatal", true))))
        assertEquals(BridgeMessage.Error("img", false), ok(env("error", JSONObject().put("message", "img").put("fatal", "yes"))))
        assertEquals(BridgeMessage.Log("warn", "hi"), ok(env("log", JSONObject().put("level", "warn").put("message", "hi"))))
        // Payload may be omitted.
        assertEquals(BridgeMessage.Close, ok(env("close", null)))
    }

    @Test
    fun badEnvelopes_areRejected() {
        assertTrue(rejected(null))
        assertTrue(rejected("[]"))
        assertTrue(rejected("not json"))
        assertTrue(rejected(env("close", v = 2)))
        assertTrue(rejected(env("close", v = "1")))
        assertTrue(rejected(env("navigate")))
        assertTrue(rejected(env("close", payload = "x")))
        assertTrue(rejected(env("rendered", JSONObject())))
        assertTrue(rejected(env("rendered", JSONObject().put("height", 0))))
        assertTrue(rejected(env("rendered", JSONObject().put("height", 1e9))))
        assertTrue(rejected(env("action", JSONObject().put("action_id", ""))))
        assertTrue(rejected(env("action", JSONObject().put("action_id", "x".repeat(200)))))
        assertTrue(rejected(env("log", JSONObject().put("message", "x".repeat(BridgeProtocol.MAX_MESSAGE_BYTES)))))
        // The limit is UTF-8 bytes: 6 000 three-byte chars fit in characters but not in 16 KB.
        assertTrue(rejected(env("log", JSONObject().put("message", "€".repeat(6_000)))))
        assertFalse(rejected(env("log", JSONObject().put("message", "€".repeat(5_000)))))
    }

    @Test
    fun rateLimit_is50PerSecond() {
        var now = 0L
        val limiter = BridgeRateLimiter { now }
        repeat(50) { assertTrue(limiter.tryAcquire()) }
        assertFalse(limiter.tryAcquire())
        now = 999
        assertFalse(limiter.tryAcquire())
        now = 1_000
        assertTrue(limiter.tryAcquire())
    }

    // MARK: - SDK → page

    @Test
    fun deliveryScript_quotesTheEnvelope() {
        val script = BridgeProtocol.deliveryScript("""{"x":"');alert(1);//"}""")
        // One JS string literal: the quote inside can't end it. org.json also escapes "/" as "\/".
        assertEquals("""window.AppsOnAirIam&&window.AppsOnAirIam._receive("{\"x\":\"');alert(1);\/\/\"}")""", script)
    }

    @Test
    fun outgoingEnvelopes_haveTheV1Shape() {
        val env = IamRenderEnvironment(400, 800, safeTopDp = 24)
        val insets = JSONObject(BridgeProtocol.insets(env))
        assertEquals(1, insets.getInt("v"))
        assertEquals("insets", insets.getString("type"))
        assertEquals(24, insets.getJSONObject("payload").getJSONObject("safe_area").getInt("top"))
        assertEquals("p2", JSONObject(BridgeProtocol.goToPage("p2")).getJSONObject("payload").getString("page_id"))
        assertTrue(JSONObject(BridgeProtocol.nextPage()).getJSONObject("payload").getBoolean("next"))
        assertFalse(JSONObject(BridgeProtocol.visibility(false)).getJSONObject("payload").getBoolean("visible"))
        assertEquals("dark", JSONObject(BridgeProtocol.theme("dark")).getJSONObject("payload").getString("theme"))
    }

    @Test
    fun initPayload_carriesEveryField() {
        val init = BridgeProtocol.initPayload(
            IamRenderEnvironment(392, 820, 48, 0, 24, 0, 1.15f, true, "dark", "rtl"), "es", false, "MODAL", "1.1.0"
        )
        for (key in listOf("bridge_version", "platform", "sdk_version", "language", "is_preview", "position",
            "viewport", "safe_area", "font_scale", "reduce_motion", "theme", "dir", "features")) {
            assertTrue(key, init.has(key))
        }
        assertEquals("android", init.getString("platform"))
        assertEquals("rtl", init.getString("dir"))
    }

    // MARK: - Document

    private val boot = "/*boot*/"

    @Test
    fun cspAndBootstrapGoFirstInHead() {
        val doc = IamHtmlDocument.prepare(
            "<!doctype html><html lang=\"en\"><head><script>page()</script></head><body>x</body></html>", boot, "light"
        )
        val head = doc.indexOf("<head>")
        assertTrue(doc.indexOf("Content-Security-Policy") > head)
        assertTrue(doc.indexOf(boot) < doc.indexOf("page()"))
        assertTrue(doc.contains("<html lang=\"en\" data-aoa-theme=\"light\">"))
    }

    @Test
    fun headerTag_isNotMistakenForHead() {
        val doc = IamHtmlDocument.prepare("<html><body><header>h</header></body></html>", boot, "dark")
        assertTrue(doc.startsWith("<html data-aoa-theme=\"dark\"><head><meta http-equiv=\"Content-Security-Policy\""))
        assertTrue(doc.contains("<header>h</header>"))
    }

    @Test
    fun fragment_isWrappedInADocument() {
        val doc = IamHtmlDocument.prepare("<div>hi</div>", boot, "light")
        assertTrue(doc.startsWith("<!doctype html><html data-aoa-theme=\"light\"><head>"))
        assertTrue(doc.endsWith("<body><div>hi</div></body></html>"))
    }

    @Test
    fun doctypeWithoutHtml_keepsTheDoctypeFirst() {
        val doc = IamHtmlDocument.prepare("<!DOCTYPE html><div>hi</div>", boot, "light")
        assertTrue(doc.startsWith("<!DOCTYPE html><html data-aoa-theme=\"light\"><head>"))
    }

    @Test
    fun pageThemeAttribute_isReplaced_andUnknownThemeIsLight() {
        val doc = IamHtmlDocument.prepare("<html data-aoa-theme='dark' class=\"x\"><head></head></html>", boot, "purple")
        assertTrue(doc.contains("<html class=\"x\" data-aoa-theme=\"light\">"))
        assertFalse(doc.contains("'dark'"))
    }

    @Test
    fun pageCsp_doesNotReplaceOurs() {
        val doc = IamHtmlDocument.prepare(
            "<html><head><meta http-equiv=\"Content-Security-Policy\" content=\"default-src *\"></head></html>", boot, "light"
        )
        assertTrue(doc.indexOf(IamHtmlDocument.CSP) < doc.indexOf("default-src *"))
    }

    @Test
    fun action_carriesTextInputs_andSkipsBadOnes() {
        fun inputs(json: JSONObject?) =
            (ok(env("action", JSONObject().put("action_id", "send").put("inputs", json))) as BridgeMessage.Action).inputs

        assertEquals(mapOf("comment" to "Too \"slow\"\nहाँ 😀"), inputs(JSONObject().put("comment", "Too \"slow\"\nहाँ 😀")))
        assertEquals(emptyMap<String, String>(), inputs(null))
        assertEquals(
            mapOf("ok" to "yes"),
            inputs(JSONObject().put("n", 5).put("blank", "  ").put("x".repeat(65), "long name").put("ok", "yes"))
        )
        val many = JSONObject().apply { repeat(20) { put("f$it", "v") } }
        assertEquals(BridgeProtocol.MAX_INPUTS, inputs(many).size)
    }

    @Test
    fun largestInputs_fitInOneEnvelope() {
        // The most the page script sends: 10 names of 64 chars and 4,000 chars of 3-byte text.
        val each = "अ".repeat(BridgeProtocol.MAX_INPUT_CHARS / BridgeProtocol.MAX_INPUTS)
        val full = JSONObject().apply { repeat(BridgeProtocol.MAX_INPUTS) { put("$it".padEnd(BridgeProtocol.MAX_INPUT_NAME_CHARS, 'n'), each) } }
        val action = ok(env("action", JSONObject().put("action_id", "send").put("inputs", full))) as BridgeMessage.Action
        assertEquals(BridgeProtocol.MAX_INPUTS, action.inputs.size)
    }

    @Test
    fun bootstrap_embedsInitSafely() {
        val script = IamBridgeScript.build(JSONObject().put("language", "</script><script>alert(1)</script>"))
        assertFalse(script.contains("</script>"))
        assertTrue(script.contains("window.AppsOnAirIamNative"))
        assertTrue(script.contains("Object.freeze(api)"))
        assertTrue(script.contains("OneSignalIamApi"))
        assertFalse(script.contains("__AOA_INIT__"))
    }

    @Test
    fun pageScalesText_onlyForTheOptOutMetaTag() {
        assertTrue(IamHtmlDocument.pageScalesText(IamHtmlDocument.PAGE_FONT_SCALE_META))
        assertTrue(IamHtmlDocument.pageScalesText("<META content='page' NAME='aoa-font-scale' />"))
        assertTrue(IamHtmlDocument.pageScalesText("<meta name=aoa-font-scale content=page>"))
        assertFalse(IamHtmlDocument.pageScalesText("<p>x</p>"))
        assertFalse(IamHtmlDocument.pageScalesText("<meta name=\"aoa-font-scale\" content=\"system\">"))
        assertFalse(IamHtmlDocument.pageScalesText("<meta name=\"aoa-font-scale-x\" content=\"page\">"))
        assertFalse(IamHtmlDocument.pageScalesText("<p>aoa-font-scale page</p>"))
    }

    @Test
    fun onlyAPageThatHandlesThemes_followsDarkMode() {
        fun scheme(html: String) =
            Regex("name=\"color-scheme\" content=\"([^\"]*)\"").find(IamHtmlDocument.prepare(html, boot, "dark"))!!.groupValues[1]
        assertEquals("light", scheme("<html><body style=\"background:#fff\">hi</body></html>"))
        assertEquals("light dark", scheme("<style>[data-aoa-theme=dark] body{background:#000}</style>hi"))
        assertEquals("light dark", scheme("<style>@media (prefers-color-scheme: dark){body{background:#000}}</style>hi"))
        assertEquals("light dark", scheme("<style>:root{color-scheme:dark}</style>hi"))
    }
}
