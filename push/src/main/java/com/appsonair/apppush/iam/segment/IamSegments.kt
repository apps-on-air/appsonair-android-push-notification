package com.appsonair.apppush.iam.segment

import com.appsonair.apppush.iam.model.IamTriggerOperator
import com.appsonair.apppush.iam.trigger.IamTriggerEvaluator
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** What a segment condition reads (`segments.schema.json` v1). */
internal enum class IamSegmentAttribute(val wire: String) {
    TAG("tag"),
    SESSION_COUNT("session_count"),
    SESSION_TOTAL_TIME("session_total_time"),
    LANGUAGE("language"),
    APP_VERSION("app_version"),
    PLATFORM("platform");

    companion object {
        fun of(raw: Any?): IamSegmentAttribute? = values().firstOrNull { it.wire == raw }
    }
}

/** One condition. [key] is the tag name (TAG only). [value] is a String, Boolean, Double or, for IN, a List. */
internal data class IamSegmentCondition(
    val attribute: IamSegmentAttribute,
    val operator: IamTriggerOperator,
    val key: String? = null,
    val value: Any? = null
)

/** One segment: OR between [rules] groups, AND inside a group. */
internal data class IamSegment(val id: String, val rules: List<List<IamSegmentCondition>>)

/** Every readable segment of the saved `segment/segments.json`, by id. */
internal class IamSegments(val byId: Map<String, IamSegment>) {
    operator fun get(id: String): IamSegment? = byId[id]

    companion object {
        val EMPTY = IamSegments(emptyMap())
    }
}

/** What segment rules are evaluated against at one moment. */
internal data class IamUserContext(
    /** The user's tags, as set with `PushUser.addTag(s)`. */
    val tags: Map<String, String> = emptyMap(),
    /** From the Subscription response (units: Q23). */
    val sessionCount: Long = 0,
    /** Seconds: the Subscription response's total plus the current Session so far. */
    val sessionTotalTimeSec: Long = 0,
    /** Lower case, `-` separated, as the messages file is chosen ("pt-br"). */
    val language: String = "",
    /** `versionName` of the host app. */
    val appVersion: String = "",
    val platform: String = PLATFORM
) {
    companion object {
        const val PLATFORM = "ANDROID"
    }
}

/**
 * Reads `segment/segments.json` (v1). A segment that can't be read in full is left out, so
 * messages that name it are skipped (fail closed) rather than shown to the wrong people.
 */
internal object IamSegmentParser {

    private const val MAX_GROUPS = 10
    private const val MAX_CONDITIONS = 10
    private const val MAX_IN_VALUES = 50

    fun parse(json: JSONObject?, problems: MutableList<String>): IamSegments {
        val arr = json?.optJSONArray("segments") ?: return IamSegments.EMPTY
        val out = LinkedHashMap<String, IamSegment>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: run { problems += "segments[$i] is not an object"; null } ?: continue
            val id = (item.opt("id") as? String)?.takeIf { it.isNotBlank() }
                ?: run { problems += "segments[$i]: id missing"; null } ?: continue
            val rules = parseRules(id, item.opt("rules"), problems) ?: continue
            if (out.containsKey(id)) { problems += "segment $id: duplicate dropped"; continue }
            out[id] = IamSegment(id, rules)
        }
        return IamSegments(out)
    }

    private fun parseRules(id: String, raw: Any?, problems: MutableList<String>): List<List<IamSegmentCondition>>? {
        val groups = raw as? JSONArray ?: run { problems += "segment $id: rules is not a list"; return null }
        if (groups.length() == 0 || groups.length() > MAX_GROUPS) {
            problems += "segment $id: needs 1–$MAX_GROUPS rule groups"; return null
        }
        return (0 until groups.length()).map { g ->
            val group = groups.opt(g) as? JSONArray
            if (group == null || group.length() == 0 || group.length() > MAX_CONDITIONS) {
                problems += "segment $id: rules[$g] needs 1–$MAX_CONDITIONS conditions"; return null
            }
            (0 until group.length()).map { c ->
                (group.opt(c) as? JSONObject)?.let(::parseCondition)
                    ?: run { problems += "segment $id: rules[$g][$c] can't be read"; return null }
            }
        }
    }

    private fun parseCondition(json: JSONObject): IamSegmentCondition? {
        val attribute = IamSegmentAttribute.of(json.opt("attribute")) ?: return null
        val operator = (json.opt("operator") as? String)
            ?.let { name -> IamTriggerOperator.values().firstOrNull { it.name == name } } ?: return null
        val key = (json.opt("key") as? String)?.takeIf { it.isNotBlank() }
        if ((attribute == IamSegmentAttribute.TAG) != (key != null)) return null
        val presence = operator == IamTriggerOperator.EXISTS || operator == IamTriggerOperator.NOT_EXISTS
        if (presence && attribute != IamSegmentAttribute.TAG) return null
        val value: Any? = when (val v = json.opt("value")) {
            null, JSONObject.NULL -> null
            is String, is Boolean -> v
            is Number -> v.toDouble().takeIf { it.isFinite() } ?: return null
            is JSONArray -> {
                if (operator != IamTriggerOperator.IN || v.length() == 0 || v.length() > MAX_IN_VALUES) return null
                (0 until v.length()).map { i ->
                    when (val e = v.opt(i)) {
                        is String, is Boolean -> e
                        is Number -> e.toDouble()
                        else -> return null
                    }
                }
            }
            else -> return null
        }
        if (presence != (value == null)) return null
        if ((operator == IamTriggerOperator.IN) != (value is List<*>)) return null
        return IamSegmentCondition(attribute, operator, key, value)
    }
}

/**
 * Pure segment evaluation: OR between groups, AND inside. Tags, session count and session time
 * compare like CUSTOM triggers. Language matches a whole tag or, for a value without a region,
 * any region of it ("es" matches "es-mx"). App versions compare part by part as numbers
 * ("1.10" > "1.9", "1.2" = "1.2.0"). Platform compares without case.
 */
internal object IamSegmentEvaluator {

    fun matches(segment: IamSegment, user: IamUserContext): Boolean =
        segment.rules.any { group -> group.all { holds(it, user) } }

    fun holds(c: IamSegmentCondition, user: IamUserContext): Boolean = when (c.attribute) {
        IamSegmentAttribute.TAG -> IamTriggerEvaluator.compare(c.operator, c.value, user.tags[c.key])
        IamSegmentAttribute.SESSION_COUNT -> IamTriggerEvaluator.compare(c.operator, c.value, user.sessionCount)
        IamSegmentAttribute.SESSION_TOTAL_TIME -> IamTriggerEvaluator.compare(c.operator, c.value, user.sessionTotalTimeSec)
        IamSegmentAttribute.LANGUAGE -> textLike(c) { languageMatches(it, user.language) }
        IamSegmentAttribute.PLATFORM -> textLike(c) { it.equals(user.platform, ignoreCase = true) }
        IamSegmentAttribute.APP_VERSION -> appVersion(c, user.appVersion)
    }

    /** EQUAL / NOT_EQUAL / IN with [same]; ordering means nothing here. */
    private inline fun textLike(c: IamSegmentCondition, same: (String) -> Boolean): Boolean = when (c.operator) {
        IamTriggerOperator.EQUAL -> (c.value as? String)?.let(same) == true
        IamTriggerOperator.NOT_EQUAL -> (c.value as? String)?.let(same) == false
        IamTriggerOperator.IN -> (c.value as? List<*>)?.any { it is String && same(it) } == true
        else -> false
    }

    private fun languageMatches(expected: String, device: String): Boolean {
        val want = expected.trim().replace('_', '-').lowercase(Locale.ROOT)
        if (want.isEmpty() || device.isEmpty()) return false
        return device == want || ('-' !in want && device.substringBefore('-') == want)
    }

    private fun appVersion(c: IamSegmentCondition, actual: String): Boolean {
        if (actual.isBlank()) return false
        fun cmp(expected: Any?): Int? = expected?.let(::versionText)?.let { compareVersions(actual, it) }
        return when (c.operator) {
            IamTriggerOperator.EQUAL -> cmp(c.value) == 0
            IamTriggerOperator.NOT_EQUAL -> cmp(c.value).let { it != null && it != 0 }
            IamTriggerOperator.IN -> (c.value as? List<*>)?.any { cmp(it) == 0 } == true
            IamTriggerOperator.GREATER -> cmp(c.value)?.let { it > 0 } == true
            IamTriggerOperator.GREATER_OR_EQUAL -> cmp(c.value)?.let { it >= 0 } == true
            IamTriggerOperator.LESS -> cmp(c.value)?.let { it < 0 } == true
            IamTriggerOperator.LESS_OR_EQUAL -> cmp(c.value)?.let { it <= 0 } == true
            else -> false
        }
    }

    /** A console number 2 or 2.5 reads as "2" / "2.5". */
    private fun versionText(v: Any): String? = when (v) {
        is String -> v
        is Double -> if (v % 1.0 == 0.0) v.toLong().toString() else v.toString()
        else -> null
    }

    /**
     * Dotted numeric versions part by part, missing parts as 0; a suffix after the numbers
     * ("1.2.0-beta") is ignored. Null when either side is not a dotted number, except that equal
     * text is still equal.
     */
    fun compareVersions(a: String, b: String): Int? {
        val pa = numericParts(a)
        val pb = numericParts(b)
        if (pa == null || pb == null) return if (a.trim() == b.trim()) 0 else null
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val d = pa.getOrElse(i) { 0L }.compareTo(pb.getOrElse(i) { 0L })
            if (d != 0) return d
        }
        return 0
    }

    private val VERSION = Regex("^\\s*v?(\\d+(?:\\.\\d+)*)")

    private fun numericParts(v: String): List<Long>? =
        VERSION.find(v)?.groupValues?.get(1)?.split('.')?.map { it.toLongOrNull() ?: return null }
}
