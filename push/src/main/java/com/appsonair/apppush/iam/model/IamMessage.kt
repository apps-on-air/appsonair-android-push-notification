package com.appsonair.apppush.iam.model

import com.appsonair.apppush.iam.render.BridgeProtocol
import org.json.JSONArray
import org.json.JSONObject

/** Where and how the native container shows a message (§4.1). */
internal enum class IamLayout { BANNER_TOP, BANNER_BOTTOM, MODAL, FULL_SCREEN, HTML }

internal enum class IamAnimation { SLIDE, FADE, NONE }

/** Container settings from `style` (§4.1, §4.5 defaults). */
internal data class IamStyle(
    val dismissible: Boolean = true,
    /** Tap on the backdrop closes a MODAL (M22). */
    val dismissOnOutsideClick: Boolean = true,
    val autoDismissSeconds: Int? = null,
    val animation: IamAnimation = IamAnimation.SLIDE,
    /** ARGB; null = the layout's default (dim for MODAL, none for banners). */
    val overlayColor: Int? = null,
    /** Position of a custom-HTML message (B2); MODAL until B2 lands. */
    val displayPosition: IamLayout = IamLayout.MODAL
    // `close_button` is drawn by the template into the page (D17); its tap arrives as the bridge's `close`.
)

internal enum class IamActionType { CLOSE, OPEN_URL, DEEP_LINK, PUSH_PROMPT, LOCATION_PROMPT, NEXT_PAGE, GO_TO_PAGE, CUSTOM }

internal enum class IamUrlTarget { BROWSER, IN_APP }

internal enum class IamLocationPrecision { APPROXIMATE, PRECISE }

/** One entry of the message's `actions[]` (§4.3): what an action id named by the page does (M7). */
internal data class IamAction(
    val id: String,
    val type: IamActionType,
    val url: String? = null,
    val target: IamUrlTarget = IamUrlTarget.BROWSER,
    val pageId: String? = null,
    val close: Boolean = true,
    /** CUSTOM: name for the app's click listener. */
    val name: String? = null,
    /** CUSTOM: additional data, flat typed scalars (M22). */
    val data: Map<String, Any> = emptyMap(),
    val precision: IamLocationPrecision = IamLocationPrecision.APPROXIMATE
)

/** One message: what the renderer and container need, and when and to whom it shows ([delivery]). */
internal data class IamMessage(
    val id: String,
    val layout: IamLayout,
    val style: IamStyle,
    val html: String,
    val pages: List<String>,
    val actions: Map<String, IamAction>,
    val minBridgeVersion: Int = 1,
    val isPreview: Boolean = false,
    val delivery: IamDelivery = IamDelivery(),
    /**
     * The language of [html]. Not always the file's: a message with no version in that language is
     * there in its default language, and says so.
     */
    val language: String? = null
) {
    /** Where the container puts it: custom HTML follows `display_position`. */
    val position: IamLayout get() = if (layout == IamLayout.HTML) style.displayPosition else layout
}

/**
 * Reads one message from `inapp/{lang}.json` (`inapp.schema.json` v1). A message
 * that can't be shown (no id or HTML, unknown layout, HTML over 64 KB, a newer bridge) is null,
 * with the reason. Bad individual actions are dropped: a page that names one gets
 * IAM_ACTION_REJECTED, the rest of the message still works.
 */
internal object IamMessageParser {

    const val MAX_HTML_BYTES = 64 * 1024
    const val NEEDS_NEWER_BRIDGE = "needs bridge"
    private const val MAX_DATA_KEYS = 10
    private const val MAX_DATA_BYTES = 2 * 1024
    private const val MAX_DATA_TEXT = 512
    private val DATA_KEY = Regex("^[A-Za-z_][A-Za-z0-9_.-]{0,63}$")
    private const val MAX_SAFE_INTEGER = 9_007_199_254_740_991.0

    class Result(val message: IamMessage?, val problems: List<String>)

    /** [fileLanguage]: the language of the file it came in, for a message that names none of its own. */
    fun parse(json: JSONObject, fileLanguage: String? = null): Result {
        val problems = mutableListOf<String>()
        fun fail(reason: String) = Result(null, problems + reason)

        val id = (json.opt("id") as? String)?.takeIf { it.isNotBlank() } ?: return fail("id missing")
        val layout = enumOrNull<IamLayout>(json.opt("layout")) ?: return fail("$id: unknown layout ${json.opt("layout")}")
        val html = json.opt("html") as? String ?: return fail("$id: html missing")
        if (html.isBlank()) return fail("$id: html empty")
        if (html.toByteArray(Charsets.UTF_8).size > MAX_HTML_BYTES) return fail("$id: html over $MAX_HTML_BYTES bytes")
        val minBridge = (json.opt("min_bridge_version") as? Int) ?: 1
        if (minBridge > BridgeProtocol.VERSION) return fail("$id: $NEEDS_NEWER_BRIDGE $minBridge, this SDK speaks ${BridgeProtocol.VERSION}")

        val style = parseStyle(json.optJSONObject("style"), layout)
        val pages = json.optJSONArray("pages")?.let { arr ->
            (0 until arr.length()).mapNotNull { (arr.opt(it) as? JSONObject)?.optString("id")?.takeIf(String::isNotBlank) }
        }.orEmpty()

        val actions = LinkedHashMap<String, IamAction>()
        json.optJSONArray("actions")?.let { arr ->
            for (i in 0 until arr.length()) {
                val action = (arr.opt(i) as? JSONObject)?.let { parseAction(it, problems) }
                if (action == null) { problems += "$id: actions[$i] dropped"; continue }
                if (actions.containsKey(action.id)) { problems += "$id: duplicate action id ${action.id} dropped"; continue }
                actions[action.id] = action
            }
        }

        val delivery = IamDeliveryParser.parse(id, json, problems) ?: return Result(null, problems)

        return Result(
            IamMessage(id, layout, style, html, pages, actions, minBridge, isPreview = json.opt("is_preview") == true, delivery = delivery,
                language = languageOf(json) ?: fileLanguage),
            problems
        )
    }

    /** The `language` of a messages file or of one message in it. */
    fun languageOf(json: JSONObject): String? = (json.opt("language") as? String)?.takeIf { it.isNotBlank() }

    private fun parseStyle(json: JSONObject?, layout: IamLayout): IamStyle {
        // Tap outside defaults on for a centred card only, judged by where it shows: custom HTML
        // follows display_position, which defaults to centred (open decision 6).
        json ?: return IamStyle(dismissOnOutsideClick = layout == IamLayout.MODAL || layout == IamLayout.HTML)
        val position = displayPosition(json.opt("display_position"))
        val resolved = if (layout == IamLayout.HTML) position else layout
        return IamStyle(
            dismissible = json.opt("dismissible") as? Boolean ?: true,
            dismissOnOutsideClick = json.opt("dismiss_on_outside_click") as? Boolean ?: (resolved == IamLayout.MODAL),
            autoDismissSeconds = (json.opt("auto_dismiss_seconds") as? Number)?.toInt()?.takeIf { it in 1..3600 },
            animation = enumOrNull<IamAnimation>(json.opt("animation")) ?: IamAnimation.SLIDE,
            overlayColor = (json.opt("overlay_color") as? String)?.let(::parseCssColor),
            displayPosition = position
        )
    }

    /** Schema v1 positions TOP / CENTER / BOTTOM / FULL; anything else is a centred card. */
    private fun displayPosition(raw: Any?): IamLayout = when (raw) {
        "TOP" -> IamLayout.BANNER_TOP
        "BOTTOM" -> IamLayout.BANNER_BOTTOM
        "FULL" -> IamLayout.FULL_SCREEN
        else -> IamLayout.MODAL
    }

    private fun parseAction(json: JSONObject, problems: MutableList<String>): IamAction? {
        val id = (json.opt("id") as? String)?.takeIf { it.isNotBlank() && it.length <= 128 } ?: return null
        val type = enumOrNull<IamActionType>(json.opt("type")) ?: run { problems += "action $id: unknown type ${json.opt("type")}"; return null }
        val url = json.opt("url") as? String
        val pageId = json.opt("page_id") as? String
        when (type) {
            IamActionType.OPEN_URL, IamActionType.DEEP_LINK -> if (url.isNullOrBlank()) { problems += "action $id: url missing"; return null }
            IamActionType.GO_TO_PAGE -> if (pageId.isNullOrBlank()) { problems += "action $id: page_id missing"; return null }
            IamActionType.CUSTOM -> if ((json.opt("name") as? String).isNullOrBlank()) { problems += "action $id: name missing"; return null }
            else -> Unit
        }
        val pageAction = type == IamActionType.NEXT_PAGE || type == IamActionType.GO_TO_PAGE
        val prompt = type == IamActionType.PUSH_PROMPT || type == IamActionType.LOCATION_PROMPT
        return IamAction(
            id = id,
            type = type,
            url = url,
            target = enumOrNull<IamUrlTarget>(json.opt("target")) ?: IamUrlTarget.BROWSER,
            pageId = pageId,
            // Page actions never close; prompts always do, so the dialog is never under the message (§4.3).
            close = when {
                pageAction -> false
                prompt -> true
                else -> json.opt("close") as? Boolean ?: true
            },
            name = json.opt("name") as? String,
            data = if (type == IamActionType.CUSTOM) parseData(id, json.optJSONObject("data"), problems) else emptyMap(),
            precision = enumOrNull<IamLocationPrecision>(json.opt("precision")) ?: IamLocationPrecision.APPROXIMATE
        )
    }

    /** CUSTOM additional data (M22): ≤ 10 keys, valid names, `aoa_` reserved, scalars only, ≤ 2 KB. All or nothing. */
    private fun parseData(actionId: String, json: JSONObject?, problems: MutableList<String>): Map<String, Any> {
        json ?: return emptyMap()
        fun bad(reason: String): Map<String, Any> { problems += "action $actionId: data dropped ($reason)"; return emptyMap() }
        if (json.length() > MAX_DATA_KEYS) return bad("more than $MAX_DATA_KEYS keys")
        if (json.toString().toByteArray(Charsets.UTF_8).size > MAX_DATA_BYTES) return bad("over $MAX_DATA_BYTES bytes")
        val out = LinkedHashMap<String, Any>()
        for (key in json.keys()) {
            if (!DATA_KEY.matches(key) || key.startsWith("aoa_")) return bad("key \"$key\" not allowed")
            out[key] = when (val v = json.opt(key)) {
                is String -> v.takeIf { it.length <= MAX_DATA_TEXT } ?: return bad("\"$key\" longer than $MAX_DATA_TEXT")
                is Boolean -> v
                is Int, is Long -> (v as Number).toLong().takeIf { kotlin.math.abs(it.toDouble()) <= MAX_SAFE_INTEGER }
                    ?: return bad("\"$key\" out of range")
                is Number -> v.toDouble().takeIf { it.isFinite() && kotlin.math.abs(it) <= MAX_SAFE_INTEGER }
                    ?: return bad("\"$key\" not a finite number in range")
                else -> return bad("\"$key\" is not a text, number or boolean")
            }
        }
        return out
    }

    private inline fun <reified E : Enum<E>> enumOrNull(value: Any?): E? =
        (value as? String)?.let { name -> enumValues<E>().firstOrNull { it.name == name } }

    /** CSS colours: #RGB, #RGBA, #RRGGBB, #RRGGBBAA (alpha last, unlike Android's #AARRGGBB). */
    fun parseCssColor(value: String): Int? {
        val hex = value.trim().removePrefix("#").takeIf { it.all { c -> c.isDigit() || c.lowercaseChar() in 'a'..'f' } } ?: return null
        val full = when (hex.length) {
            3, 4 -> hex.map { "$it$it" }.joinToString("")
            6, 8 -> hex
            else -> return null
        }
        val rgb = full.substring(0, 6).toLong(16)
        val alpha = if (full.length == 8) full.substring(6, 8).toLong(16) else 0xFF
        return ((alpha shl 24) or rgb).toInt()
    }
}

/** For tests and previews: `[]` of messages → parsed list (bad ones skipped). */
internal fun IamMessageParser.parseAll(arr: JSONArray?): List<IamMessage> =
    arr?.let { (0 until it.length()).mapNotNull { i -> (it.opt(i) as? JSONObject)?.let(::parse)?.message } }.orEmpty()
