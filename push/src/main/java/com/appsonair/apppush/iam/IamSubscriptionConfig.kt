package com.appsonair.apppush.iam

import org.json.JSONArray
import org.json.JSONObject

/**
 * The in-app messaging settings from the last `POST /subscriptions` response (§4.5).
 *
 * Immutable: a new response produces a new value that replaces this one whole, so readers on
 * other threads never see flags from one response and domains from another. Values change only
 * at the next registration (M35).
 */
internal data class IamSubscriptionConfig(
    /** False: show nothing, including saved messages (M23). Fails closed when never received. */
    val isIAMEnabled: Boolean = false,
    /** Stored only; what the SDK does when false is open (Q27). */
    val isPushEnabled: Boolean = true,
    /** CDN hosts in the backend's priority order, bare hostnames (M26). */
    val cdnDomains: List<String> = emptyList(),
    /** Sessions so far, from the backend (units open, Q23). */
    val sessionCount: Long = 0,
    /** Total time in app so far, in seconds (assumption, Q23). */
    val sessionTotalTimeSec: Long = 0,
    /** This device is in the console's Test devices list (M33). */
    val isTestDevice: Boolean = false,
    /** Ids of SPECIFIC_PEOPLE messages that include this device's user (M33). */
    val specificPeopleMessageIds: Set<String> = emptySet(),
    /** When this config was received, epoch ms; 0 when never received. */
    val receivedAtMs: Long = 0
) {
    /** True once a Subscription response has been applied on this install. */
    val isReceived: Boolean get() = receivedAtMs > 0

    fun toJson(): JSONObject = JSONObject()
        .put(KEY_IAM_ENABLED, isIAMEnabled)
        .put(KEY_PUSH_ENABLED, isPushEnabled)
        .put(KEY_CDN_DOMAINS, JSONArray(cdnDomains))
        .put(KEY_SESSION_COUNT, sessionCount)
        .put(KEY_SESSION_TOTAL_TIME, sessionTotalTimeSec)
        .put(KEY_TEST_DEVICE, isTestDevice)
        .put(KEY_SPECIFIC_PEOPLE, JSONArray(specificPeopleMessageIds.toList()))
        .put(KEY_RECEIVED_AT, receivedAtMs)

    companion object {
        // Same names as the Subscription response, so the saved file and the wire read alike.
        const val KEY_IAM_ENABLED = "isInAppMessagingEnabled"
        const val KEY_PUSH_ENABLED = "isPushEnabled"
        const val KEY_CDN_DOMAINS = "cdnDomains"
        const val KEY_SESSION_COUNT = "sessionCount"
        const val KEY_SESSION_TOTAL_TIME = "sessionTotalTime"
        const val KEY_TEST_DEVICE = "isTestDevice"
        const val KEY_SPECIFIC_PEOPLE = "specificPeopleMessageIds"
        const val KEY_RECEIVED_AT = "receivedAtMs"
    }
}

/**
 * Reads the IAM fields of a Subscription response strictly, one field at a time (§4.5).
 *
 * A field that is missing, has the wrong JSON type, or holds no valid value keeps the previous
 * value for that field, and is reported in [Result.warnings]. Nothing is coerced: `"true"` is
 * not a boolean and `"42"` is not a number.
 */
internal object SubscriptionConfigParser {

    data class Result(val config: IamSubscriptionConfig, val warnings: List<String>)

    /** More than this many domains is a backend mistake; the rest are ignored. */
    const val MAX_CDN_DOMAINS = 10

    /** At most this many specific-people ids are kept. */
    const val MAX_SPECIFIC_PEOPLE_IDS = 1000

    // RFC 1123 hostname: labels of letters, digits and inner hyphens, at least one dot, no
    // trailing dot. No scheme, port, path, userinfo or IP literal: domains are https hosts only.
    private val HOSTNAME = Regex(
        "^(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z](?:[a-z0-9-]{0,61}[a-z0-9])?$"
    )

    /** Whether [body] carries the config at all. Without the flag it is a response whose config failed (§8.3). */
    fun hasConfig(body: JSONObject): Boolean = body.has(IamSubscriptionConfig.KEY_IAM_ENABLED)

    fun parse(body: JSONObject, previous: IamSubscriptionConfig, nowMs: Long): Result {
        val warnings = mutableListOf<String>()
        val k = IamSubscriptionConfig

        fun boolean(key: String, fallback: Boolean): Boolean {
            if (!body.has(key)) { warnings += "$key missing"; return fallback }
            return when (val v = body.opt(key)) {
                is Boolean -> v
                else -> { warnings += "$key is not a boolean ($v)"; fallback }
            }
        }

        fun count(key: String, fallback: Long): Long {
            if (!body.has(key)) { warnings += "$key missing"; return fallback }
            val v = body.opt(key)
            val n = (v as? Number)?.let { num ->
                when (num) {
                    is Int, is Long -> num.toLong()
                    else -> num.toDouble().takeIf { it % 1.0 == 0.0 && it in 0.0..9.007199254740991E15 }?.toLong()
                }
            }
            if (n == null || n < 0) { warnings += "$key is not a non-negative integer ($v)"; return fallback }
            return n
        }

        val domains = parseDomains(body, k.KEY_CDN_DOMAINS, warnings) ?: previous.cdnDomains
        val specificPeople = parseIds(body, k.KEY_SPECIFIC_PEOPLE, warnings) ?: previous.specificPeopleMessageIds

        val config = IamSubscriptionConfig(
            isIAMEnabled = boolean(k.KEY_IAM_ENABLED, previous.isIAMEnabled),
            isPushEnabled = boolean(k.KEY_PUSH_ENABLED, previous.isPushEnabled),
            cdnDomains = domains,
            sessionCount = count(k.KEY_SESSION_COUNT, previous.sessionCount),
            sessionTotalTimeSec = count(k.KEY_SESSION_TOTAL_TIME, previous.sessionTotalTimeSec),
            isTestDevice = boolean(k.KEY_TEST_DEVICE, previous.isTestDevice),
            specificPeopleMessageIds = specificPeople,
            receivedAtMs = nowMs
        )
        return Result(config, warnings)
    }

    /** Valid hosts in order, deduped; null (keep previous) when missing, not an array, or none valid. */
    private fun parseDomains(body: JSONObject, key: String, warnings: MutableList<String>): List<String>? {
        if (!body.has(key)) { warnings += "$key missing"; return null }
        val arr = body.opt(key) as? JSONArray
            ?: run { warnings += "$key is not an array"; return null }
        val out = LinkedHashSet<String>()
        for (i in 0 until arr.length()) {
            val host = (arr.opt(i) as? String)?.trim()?.lowercase()
            if (host == null || !HOSTNAME.matches(host)) {
                warnings += "$key[$i] is not a valid host (${arr.opt(i)}) — skipped"
                continue
            }
            if (out.size == MAX_CDN_DOMAINS) {
                warnings += "$key has more than $MAX_CDN_DOMAINS hosts — the rest ignored"
                break
            }
            out += host
        }
        if (out.isEmpty()) { warnings += "$key has no valid host"; return null }
        return out.toList()
    }

    /** Non-blank string ids; null (keep previous) when missing or not an array. An empty array is valid. */
    private fun parseIds(body: JSONObject, key: String, warnings: MutableList<String>): Set<String>? {
        if (!body.has(key)) { warnings += "$key missing"; return null }
        val arr = body.opt(key) as? JSONArray
            ?: run { warnings += "$key is not an array"; return null }
        val out = LinkedHashSet<String>()
        for (i in 0 until arr.length()) {
            val id = (arr.opt(i) as? String)?.takeIf { it.isNotBlank() }
            if (id == null) { warnings += "$key[$i] is not an id (${arr.opt(i)}) — skipped"; continue }
            if (out.size == MAX_SPECIFIC_PEOPLE_IDS) {
                warnings += "$key has more than $MAX_SPECIFIC_PEOPLE_IDS ids — the rest ignored"
                break
            }
            out += id
        }
        return out
    }

    /** Reads a config saved by [IamSubscriptionConfig.toJson]; null when the file is damaged. */
    fun fromSaved(json: JSONObject): IamSubscriptionConfig? = runCatching {
        val k = IamSubscriptionConfig
        fun strings(key: String): List<String> =
            json.getJSONArray(key).let { a -> (0 until a.length()).map { a.getString(it) } }
        IamSubscriptionConfig(
            isIAMEnabled = json.getBoolean(k.KEY_IAM_ENABLED),
            isPushEnabled = json.getBoolean(k.KEY_PUSH_ENABLED),
            cdnDomains = strings(k.KEY_CDN_DOMAINS).filter { HOSTNAME.matches(it) },
            sessionCount = json.getLong(k.KEY_SESSION_COUNT),
            sessionTotalTimeSec = json.getLong(k.KEY_SESSION_TOTAL_TIME),
            isTestDevice = json.getBoolean(k.KEY_TEST_DEVICE),
            specificPeopleMessageIds = strings(k.KEY_SPECIFIC_PEOPLE).toSet(),
            receivedAtMs = json.getLong(k.KEY_RECEIVED_AT)
        )
    }.getOrNull()
}
