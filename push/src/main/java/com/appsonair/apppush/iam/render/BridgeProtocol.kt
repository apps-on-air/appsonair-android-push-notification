package com.appsonair.apppush.iam.render

import org.json.JSONArray
import org.json.JSONObject

/** A message from the page, after the envelope checks (§5.3). */
internal sealed class BridgeMessage {
    /** The page is laid out: [height] in CSS px (= dp). Gate to show the message. */
    data class Rendered(
        val height: Int,
        val pageId: String?,
        val pages: List<String>,
        val features: List<String>
    ) : BridgeMessage()

    data class Resize(val height: Int) : BridgeMessage()

    /** The page names an action id; what it does comes from the message's `actions[]` (M7). */
    data class Action(
        val actionId: String,
        val pageId: String?,
        /** What the user filled in, by `data-aoa-input` name. For the app only; never recorded. */
        val inputs: Map<String, String> = emptyMap()
    ) : BridgeMessage()

    data class PageView(val pageId: String) : BridgeMessage()

    /** Only `CLOSE_BUTTON` comes from the page. */
    object Close : BridgeMessage()

    data class Error(val message: String, val fatal: Boolean) : BridgeMessage()

    data class Log(val level: String, val message: String) : BridgeMessage()
}

/**
 * The page ↔ SDK bridge, version 1 (§5.3): envelope `{ v, id, type, ts, payload }` both ways.
 * Pure: parsing and building only, no WebView.
 */
internal object BridgeProtocol {

    const val VERSION = 1

    /** Envelopes larger than this many UTF-8 bytes are dropped unread. */
    const val MAX_MESSAGE_BYTES = 16 * 1024

    /** Features this SDK offers the page in `init`. */
    val FEATURES = listOf("go_to_page", "visibility", "insets", "theme")

    /** A height above this is a page bug, not a layout; clamped by the container anyway. */
    private const val MAX_HEIGHT = 100_000

    private const val MAX_ID_CHARS = 128
    private const val MAX_TEXT_CHARS = 2_048

    /** Form values sent with a tap. Together they stay under [MAX_MESSAGE_BYTES] in any script. */
    const val MAX_INPUTS = 10
    const val MAX_INPUT_NAME_CHARS = 64
    const val MAX_INPUT_CHARS = 4_000

    sealed class Parsed {
        class Ok(val message: BridgeMessage) : Parsed()
        class Rejected(val reason: String) : Parsed()
    }

    /** UTF-8 byte length without allocating the encoded bytes. */
    private fun utf8Length(s: String): Int {
        var bytes = 0
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c.code < 0x80 -> bytes += 1
                c.code < 0x800 -> bytes += 2
                Character.isHighSurrogate(c) && i + 1 < s.length && Character.isLowSurrogate(s[i + 1]) -> { bytes += 4; i++ }
                else -> bytes += 3
            }
            i++
        }
        return bytes
    }

    fun parse(raw: String?): Parsed {
        if (raw == null) return reject("empty")
        // Cheap first: every char is at least one byte, at most three for a BMP char / surrogate.
        if (raw.length > MAX_MESSAGE_BYTES || (raw.length * 3 > MAX_MESSAGE_BYTES && utf8Length(raw) > MAX_MESSAGE_BYTES)) {
            return reject("larger than $MAX_MESSAGE_BYTES bytes")
        }
        val env = runCatching { JSONObject(raw) }.getOrNull() ?: return reject("not a JSON object")
        val v = env.opt("v")
        if (v !is Int) return reject("v is not an integer")
        if (v > VERSION || v < 1) return reject("unsupported bridge version $v")
        val type = env.opt("type") as? String ?: return reject("type missing")
        val payload = when (val p = env.opt("payload")) {
            null, JSONObject.NULL -> JSONObject()
            is JSONObject -> p
            else -> return reject("payload is not an object")
        }

        val message: BridgeMessage = when (type) {
            "rendered" -> BridgeMessage.Rendered(
                height = height(payload) ?: return reject("rendered without a valid height"),
                pageId = id(payload, "page_id"),
                pages = ids(payload.optJSONArray("pages")),
                features = ids(payload.optJSONArray("features"))
            )
            "resize" -> BridgeMessage.Resize(height(payload) ?: return reject("resize without a valid height"))
            "action" -> BridgeMessage.Action(
                actionId = id(payload, "action_id") ?: return reject("action without action_id"),
                pageId = id(payload, "page_id"),
                inputs = inputs(payload.optJSONObject("inputs"))
            )
            "page_view" -> BridgeMessage.PageView(id(payload, "page_id") ?: return reject("page_view without page_id"))
            "close" -> BridgeMessage.Close
            "error" -> BridgeMessage.Error(
                message = text(payload, "message"),
                fatal = payload.opt("fatal") == true
            )
            "log" -> BridgeMessage.Log(level = text(payload, "level").ifEmpty { "debug" }, message = text(payload, "message"))
            else -> return reject("unknown type \"${type.take(32)}\"")
        }
        return Parsed.Ok(message)
    }

    // MARK: - SDK → page

    /** `init`, delivered by the bootstrap at DOMContentLoaded (see IamBridgeScript). */
    fun initPayload(env: IamRenderEnvironment, language: String, isPreview: Boolean, position: String, sdkVersion: String) =
        JSONObject()
            .put("bridge_version", VERSION)
            .put("platform", "android")
            .put("sdk_version", sdkVersion)
            .put("language", language)
            .put("is_preview", isPreview)
            .put("position", position)
            .put("viewport", env.viewportJson())
            .put("safe_area", env.safeAreaJson())
            .put("font_scale", Math.round(env.fontScale * 100) / 100.0) // 1.3, not 1.2999999523
            .put("reduce_motion", env.reduceMotion)
            .put("theme", env.theme)
            .put("dir", env.dir)
            .put("features", JSONArray(FEATURES))

    fun insets(env: IamRenderEnvironment) =
        envelope("insets", JSONObject().put("viewport", env.viewportJson()).put("safe_area", env.safeAreaJson()))

    fun goToPage(pageId: String) = envelope("go_to_page", JSONObject().put("page_id", pageId))

    fun nextPage() = envelope("go_to_page", JSONObject().put("next", true))

    fun visibility(visible: Boolean) = envelope("visibility", JSONObject().put("visible", visible))

    fun theme(theme: String) = envelope("theme", JSONObject().put("theme", theme))

    private var nativeSeq = 0

    @Synchronized
    private fun envelope(type: String, payload: JSONObject): String = JSONObject()
        .put("v", VERSION)
        .put("id", "n-${++nativeSeq}")
        .put("type", type)
        .put("ts", System.currentTimeMillis())
        .put("payload", payload)
        .toString()

    /** The JavaScript that hands [envelope] to the page. Quoted, so the envelope can't break out of the string. */
    fun deliveryScript(envelope: String): String =
        "window.AppsOnAirIam&&window.AppsOnAirIam._receive(${JSONObject.quote(envelope)})"

    // MARK: - helpers

    private fun reject(reason: String) = Parsed.Rejected(reason)

    private fun height(payload: JSONObject): Int? {
        val n = payload.opt("height") as? Number ?: return null
        val d = n.toDouble()
        if (d.isNaN() || d <= 0 || d > MAX_HEIGHT) return null
        return kotlin.math.ceil(d).toInt()
    }

    private fun id(payload: JSONObject, key: String): String? =
        (payload.opt(key) as? String)?.takeIf { it.isNotBlank() && it.length <= MAX_ID_CHARS }

    private fun ids(arr: JSONArray?): List<String> {
        arr ?: return emptyList()
        return (0 until minOf(arr.length(), 50)).mapNotNull { i ->
            (arr.opt(i) as? String)?.takeIf { it.isNotBlank() && it.length <= MAX_ID_CHARS }
        }
    }

    /** Values that aren't text are skipped: a bad field must not cost the tap. */
    private fun inputs(obj: JSONObject?): Map<String, String> {
        obj ?: return emptyMap()
        val values = LinkedHashMap<String, String>()
        for (name in obj.keys()) {
            if (values.size == MAX_INPUTS) break
            if (name.isBlank() || name.length > MAX_INPUT_NAME_CHARS) continue
            val value = obj.opt(name) as? String ?: continue
            if (value.isNotBlank()) values[name] = value.take(MAX_INPUT_CHARS)
        }
        return values
    }

    private fun text(payload: JSONObject, key: String): String =
        ((payload.opt(key) as? String) ?: "").take(MAX_TEXT_CHARS)
}

/** At most [limit] messages in any one-second window (§5.3: 50 / s). */
internal class BridgeRateLimiter(private val limit: Int = 50, private val clock: () -> Long) {
    private val times = ArrayDeque<Long>()

    @Synchronized
    fun tryAcquire(): Boolean {
        val now = clock()
        while (times.isNotEmpty() && now - times.first() >= 1_000) times.removeFirst()
        if (times.size >= limit) return false
        times.addLast(now)
        return true
    }
}
