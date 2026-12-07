package com.appsonair.apppush.iam.trigger

import com.appsonair.apppush.iam.model.IamDelivery
import com.appsonair.apppush.iam.model.IamTriggerCondition
import com.appsonair.apppush.iam.model.IamTriggerKind
import com.appsonair.apppush.iam.model.IamTriggerOperator

/** What the triggers are evaluated against at one moment. */
internal data class IamTriggerContext(
    val triggers: Map<String, Any>,
    /** Foreground time since the Session started. */
    val sessionElapsedMs: Long,
    /** Since the last message (any) became visible; null = none yet. */
    val sinceLastShownMs: Long?,
    /** This is the Session's app-open check: messages with no triggers may match. */
    val appOpen: Boolean
)

/** [matched] now; else, when a timer could make it match, check again in [recheckInMs]. */
internal data class IamTriggerResult(val matched: Boolean, val recheckInMs: Long? = null)

/**
 * Pure trigger evaluation (§4.4, §8.5): OR between groups, AND inside a group. No triggers =
 * "on app open", matched only by the Session's app-open check. SESSION_TIME and MIN_TIME_SINCE
 * count seconds with 0.3 s tolerance; an unmet `GREATER*` timer gives a recheck time when every
 * other condition of its group already holds.
 *
 * Comparisons follow the console value's type: a number compares numbers (text that parses as a
 * number counts), a boolean compares booleans (text "true" / "false" counts), anything else
 * compares text. A missing trigger only satisfies `NOT_EXISTS`.
 */
internal object IamTriggerEvaluator {

    const val TIMER_TOLERANCE_MS = 300L

    fun evaluate(delivery: IamDelivery, context: IamTriggerContext): IamTriggerResult {
        if (delivery.isOnAppOpen) return IamTriggerResult(context.appOpen)
        var recheck: Long? = null
        for (group in delivery.triggers) {
            var allMet = true
            var waitMs = 0L
            var waitable = true
            for (condition in group) {
                if (holds(condition, context)) continue
                allMet = false
                val wait = timeUntilHolds(condition, context)
                if (wait == null) waitable = false else waitMs = maxOf(waitMs, wait)
            }
            if (allMet) return IamTriggerResult(true)
            if (waitable) recheck = minOf(recheck ?: Long.MAX_VALUE, waitMs)
        }
        return IamTriggerResult(false, recheck)
    }

    fun holds(c: IamTriggerCondition, context: IamTriggerContext): Boolean = when (c.kind) {
        IamTriggerKind.CUSTOM -> compare(c.operator, c.value, context.triggers[c.property])
        IamTriggerKind.SESSION_TIME -> timer(c, context.sessionElapsedMs)
        // Nothing shown yet counts as "a very long time ago".
        IamTriggerKind.MIN_TIME_SINCE -> context.sinceLastShownMs?.let { timer(c, it) }
            ?: (c.operator == IamTriggerOperator.GREATER || c.operator == IamTriggerOperator.GREATER_OR_EQUAL)
    }

    /** Milliseconds until an unmet timer condition holds by itself; null = time won't fix it. */
    private fun timeUntilHolds(c: IamTriggerCondition, context: IamTriggerContext): Long? {
        if (c.operator != IamTriggerOperator.GREATER && c.operator != IamTriggerOperator.GREATER_OR_EQUAL) return null
        val elapsed = when (c.kind) {
            IamTriggerKind.SESSION_TIME -> context.sessionElapsedMs
            IamTriggerKind.MIN_TIME_SINCE -> context.sinceLastShownMs ?: return null
            IamTriggerKind.CUSTOM -> return null
        }
        val thresholdMs = ((c.value as Double) * 1000).toLong()
        // GREATER needs strictly more: one millisecond past the tolerance line.
        val extra = if (c.operator == IamTriggerOperator.GREATER) 1 else 0
        return (thresholdMs - TIMER_TOLERANCE_MS - elapsed + extra).coerceAtLeast(0)
    }

    private fun timer(c: IamTriggerCondition, elapsedMs: Long): Boolean {
        val thresholdMs = (c.value as Double) * 1000
        val withTolerance = elapsedMs + TIMER_TOLERANCE_MS
        return when (c.operator) {
            IamTriggerOperator.GREATER -> withTolerance > thresholdMs
            IamTriggerOperator.GREATER_OR_EQUAL -> withTolerance >= thresholdMs
            IamTriggerOperator.LESS -> elapsedMs < thresholdMs
            IamTriggerOperator.LESS_OR_EQUAL -> elapsedMs <= thresholdMs
            else -> false
        }
    }

    /**
     * [actual] against the console's [expected] value with [operator]; shared with segment rules.
     * [expected] is a String, Boolean, Double or, for IN, a List of those.
     */
    fun compare(operator: IamTriggerOperator, expected: Any?, actual: Any?): Boolean {
        when (operator) {
            IamTriggerOperator.EXISTS -> return actual != null
            IamTriggerOperator.NOT_EXISTS -> return actual == null
            else -> if (actual == null) return false
        }
        if (operator == IamTriggerOperator.IN) {
            return (expected as? List<*>)?.any { it != null && equal(it, actual!!) } == true
        }
        expected ?: return false
        return when (operator) {
            IamTriggerOperator.EQUAL -> equal(expected, actual!!)
            IamTriggerOperator.NOT_EQUAL -> !equal(expected, actual!!)
            else -> {
                // Ordering only makes sense between numbers.
                val e = (expected as? Double) ?: return false
                val a = asNumber(actual!!) ?: return false
                when (operator) {
                    IamTriggerOperator.GREATER -> a > e
                    IamTriggerOperator.GREATER_OR_EQUAL -> a >= e
                    IamTriggerOperator.LESS -> a < e
                    IamTriggerOperator.LESS_OR_EQUAL -> a <= e
                    else -> false
                }
            }
        }
    }

    private fun equal(expected: Any, actual: Any): Boolean = when (expected) {
        is Double -> asNumber(actual) == expected
        is Boolean -> asBoolean(actual) == expected
        else -> asText(actual) == expected.toString()
    }

    private fun asNumber(v: Any): Double? = when (v) {
        is Number -> v.toDouble()
        is String -> v.trim().toDoubleOrNull()
        else -> null
    }

    private fun asBoolean(v: Any): Boolean? = when (v) {
        is Boolean -> v
        is String -> when (v.trim().lowercase()) { "true" -> true; "false" -> false; else -> null }
        else -> null
    }

    /** Whole numbers as integers, so 3.0 equals "3". */
    private fun asText(v: Any): String = when (v) {
        is Double -> if (v % 1.0 == 0.0 && kotlin.math.abs(v) < 1e15) v.toLong().toString() else v.toString()
        is Float -> asText(v.toDouble())
        else -> v.toString()
    }
}
