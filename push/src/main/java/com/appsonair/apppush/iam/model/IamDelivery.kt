package com.appsonair.apppush.iam.model

import org.json.JSONArray
import org.json.JSONObject
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

internal enum class IamStatus { ACTIVE, SCHEDULED }

internal enum class IamAudienceType { ALL, SEGMENT, SPECIFIC_PEOPLE, TEST_DEVICES }

/** Who sees a message (§4.4, M32, M33). Never user, device or subscription ids. */
internal data class IamAudience(
    val type: IamAudienceType = IamAudienceType.ALL,
    val segmentIds: List<String> = emptyList(),
    val excludedSegmentIds: List<String> = emptyList()
)

internal enum class IamRedisplayMode { ONCE, EVERY_TIME, LIMITED }

/** How often one install sees a message (§4.4). Counted on the device per install. */
internal data class IamRedisplay(
    val mode: IamRedisplayMode = IamRedisplayMode.ONCE,
    /** LIMITED: 1–100 displays in all. */
    val limit: Int = 1,
    /** Gap after a display before the next one may show. */
    val delaySeconds: Long = 0
)

internal enum class IamTriggerKind { CUSTOM, SESSION_TIME, MIN_TIME_SINCE }

internal enum class IamTriggerOperator {
    EQUAL, NOT_EQUAL, GREATER, GREATER_OR_EQUAL, LESS, LESS_OR_EQUAL, EXISTS, NOT_EXISTS, IN
}

/**
 * One condition (§4.4). CUSTOM compares the app's trigger [property]; SESSION_TIME and
 * MIN_TIME_SINCE compare seconds. [value] is a String, Boolean, Double or, for IN, a List.
 */
internal data class IamTriggerCondition(
    val kind: IamTriggerKind,
    val operator: IamTriggerOperator,
    val property: String? = null,
    val value: Any? = null
)

/** When and to whom a message may show: the fields eligibility (A4) and triggers (A5) read. */
internal data class IamDelivery(
    val status: IamStatus = IamStatus.ACTIVE,
    /** Empty = both. Upper case, as published. */
    val platforms: Set<String> = emptySet(),
    val audience: IamAudience = IamAudience(),
    /** OR of AND groups; empty = on app open (once per Session). */
    val triggers: List<List<IamTriggerCondition>> = emptyList(),
    val redisplay: IamRedisplay = IamRedisplay(),
    /** Place in the queue: lowest first (0, 1, 2, …). Missing = 0, as the backend leaves 0 out of the file. */
    val priority: Int = 0,
    /** Epoch ms, server time; null = live now / never expires. */
    val startAtMs: Long? = null,
    val endAtMs: Long? = null
) {
    val isOnAppOpen: Boolean get() = triggers.isEmpty()

    /** Trigger keys any condition reads: a change to one of them "re-triggers" the message (§8.5). */
    val triggerKeys: Set<String> by lazy { triggers.flatten().mapNotNull { it.property }.toSet() }
}

/**
 * Reads the delivery fields of a message (`inapp.schema.json` v1). Defaults for omitted fields as
 * the schema gives them. A message whose triggers or schedule can't be read is not shown:
 * showing it at the wrong moment is worse than not at all.
 */
internal object IamDeliveryParser {

    const val MAX_GROUPS = 10
    const val MAX_CONDITIONS = 10
    private const val MAX_IN_VALUES = 100

    fun parse(id: String, json: JSONObject, problems: MutableList<String>): IamDelivery? {
        val status = when (val s = json.opt("status")) {
            null -> IamStatus.ACTIVE
            else -> enumOrNull<IamStatus>(s) ?: run { problems += "$id: unknown status $s"; return null }
        }
        val platforms = (json.opt("platforms") as? JSONArray)?.let { arr ->
            (0 until arr.length()).mapNotNull { (arr.opt(it) as? String)?.uppercase(Locale.ROOT) }.toSet()
        }.orEmpty()

        val audience = parseAudience(id, json.optJSONObject("audience"), problems) ?: return null
        val triggers = parseTriggers(id, json.opt("triggers"), problems) ?: return null
        val redisplay = parseRedisplay(id, json.optJSONObject("redisplay"), problems) ?: return null

        val startAt = json.opt("start_at")?.let { raw ->
            parseTime(raw) ?: run { problems += "$id: start_at \"$raw\" is not a time"; return null }
        }
        val endAt = json.opt("end_at")?.let { raw ->
            parseTime(raw) ?: run { problems += "$id: end_at \"$raw\" is not a time"; return null }
        }
        return IamDelivery(
            status = status,
            platforms = platforms,
            audience = audience,
            triggers = triggers,
            redisplay = redisplay,
            priority = (json.opt("priority") as? Number)?.toInt() ?: 0,
            startAtMs = startAt,
            endAtMs = endAt
        )
    }

    private fun parseAudience(id: String, json: JSONObject?, problems: MutableList<String>): IamAudience? {
        json ?: return IamAudience()
        val type = enumOrNull<IamAudienceType>(json.opt("type")) ?: run {
            problems += "$id: unknown audience type ${json.opt("type")}"
            return null
        }
        return IamAudience(type, strings(json.optJSONArray("segment_ids")), strings(json.optJSONArray("excluded_segment_ids")))
    }

    private fun parseRedisplay(id: String, json: JSONObject?, problems: MutableList<String>): IamRedisplay? {
        json ?: return IamRedisplay()
        val mode = enumOrNull<IamRedisplayMode>(json.opt("mode")) ?: run {
            problems += "$id: unknown redisplay mode ${json.opt("mode")}"
            return null
        }
        val limit = (json.opt("limit") as? Number)?.toInt() ?: 1
        if (mode == IamRedisplayMode.LIMITED && limit !in 1..100) {
            problems += "$id: redisplay limit $limit outside 1–100"
            return null
        }
        val delay = (json.opt("delay_seconds") as? Number)?.toLong()?.coerceAtLeast(0) ?: 0
        return IamRedisplay(mode, if (mode == IamRedisplayMode.LIMITED) limit else 1, delay)
    }

    private fun parseTriggers(id: String, raw: Any?, problems: MutableList<String>): List<List<IamTriggerCondition>>? {
        if (raw == null || raw == JSONObject.NULL) return emptyList()
        val groups = raw as? JSONArray ?: run { problems += "$id: triggers is not a list"; return null }
        if (groups.length() > MAX_GROUPS) { problems += "$id: more than $MAX_GROUPS trigger groups"; return null }
        val out = mutableListOf<List<IamTriggerCondition>>()
        for (g in 0 until groups.length()) {
            val group = groups.opt(g) as? JSONArray ?: run { problems += "$id: triggers[$g] is not a list"; return null }
            if (group.length() == 0) continue
            if (group.length() > MAX_CONDITIONS) { problems += "$id: more than $MAX_CONDITIONS conditions in triggers[$g]"; return null }
            val conditions = (0 until group.length()).map { c ->
                (group.opt(c) as? JSONObject)?.let { parseCondition(it) }
                    ?: run { problems += "$id: triggers[$g][$c] can't be read"; return null }
            }
            out += conditions
        }
        // Every group was empty: a list was meant, but nothing can match it. Fail closed.
        if (groups.length() > 0 && out.isEmpty()) { problems += "$id: triggers has only empty groups"; return null }
        return out
    }

    private fun parseCondition(json: JSONObject): IamTriggerCondition? {
        val kind = enumOrNull<IamTriggerKind>(json.opt("kind")) ?: return null
        // Timers carry no operator in schema v1: "at least `value` seconds".
        val operator = if (kind != IamTriggerKind.CUSTOM && !json.has("operator")) {
            IamTriggerOperator.GREATER_OR_EQUAL
        } else {
            enumOrNull<IamTriggerOperator>(json.opt("operator")) ?: return null
        }
        val property = (json.opt("property") as? String)?.takeIf { it.isNotBlank() }
        val value: Any? = when (val v = json.opt("value")) {
            null, JSONObject.NULL -> null
            is String, is Boolean -> v
            is Number -> v.toDouble().takeIf { it.isFinite() } ?: return null
            is JSONArray -> if (operator == IamTriggerOperator.IN && v.length() <= MAX_IN_VALUES) {
                (0 until v.length()).map { i ->
                    when (val e = v.opt(i)) {
                        is String, is Boolean -> e
                        is Number -> e.toDouble()
                        else -> return null
                    }
                }
            } else return null
            else -> return null
        }
        return when (kind) {
            IamTriggerKind.CUSTOM -> {
                property ?: return null
                val needsValue = operator != IamTriggerOperator.EXISTS && operator != IamTriggerOperator.NOT_EXISTS
                if (needsValue && value == null) return null
                if (operator == IamTriggerOperator.IN && value !is List<*>) return null
                IamTriggerCondition(kind, operator, property, value)
            }
            // Timers compare seconds with an ordering operator.
            IamTriggerKind.SESSION_TIME, IamTriggerKind.MIN_TIME_SINCE -> {
                if (value !is Double || value < 0) return null
                if (operator !in TIMER_OPERATORS) return null
                IamTriggerCondition(kind, operator, null, value)
            }
        }
    }

    private val TIMER_OPERATORS = setOf(
        IamTriggerOperator.GREATER, IamTriggerOperator.GREATER_OR_EQUAL,
        IamTriggerOperator.LESS, IamTriggerOperator.LESS_OR_EQUAL
    )

    /** ISO-8601 UTC with or without milliseconds, or epoch milliseconds. */
    fun parseTime(raw: Any?): Long? {
        if (raw is Number) return raw.toLong().takeIf { it > 0 }
        val text = (raw as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        for (pattern in TIME_PATTERNS) {
            val format = SimpleDateFormat(pattern, Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC"); isLenient = false }
            val pos = ParsePosition(0)
            val date = format.parse(text, pos)
            if (date != null && pos.index == text.length) return date.time
        }
        return null
    }

    private val TIME_PATTERNS = listOf("yyyy-MM-dd'T'HH:mm:ss.SSSX", "yyyy-MM-dd'T'HH:mm:ssX")

    private fun strings(arr: JSONArray?): List<String> =
        arr?.let { a -> (0 until a.length()).mapNotNull { (a.opt(it) as? String)?.takeIf(String::isNotBlank) } }.orEmpty()

    private inline fun <reified E : Enum<E>> enumOrNull(value: Any?): E? =
        (value as? String)?.let { name -> enumValues<E>().firstOrNull { it.name == name } }
}
