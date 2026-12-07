package com.appsonair.apppush.iam.queue

import com.appsonair.apppush.iam.IamSnapshot
import com.appsonair.apppush.iam.model.IamAudienceType
import com.appsonair.apppush.iam.model.IamMessage

/** Times one eligibility check runs at. */
internal data class IamClock(
    /** Device wall clock, for the display counters and the 72 h limit. */
    val deviceMs: Long,
    /** Device clock corrected by the CDN `Date` offset, for `start_at` / `end_at`. */
    val serverMs: Long
)

/**
 * Whether a message may show now, ignoring triggers (§8.4). Null = yes; otherwise the reason.
 * The full check with segment rules and the shared vectors is A4.
 */
internal fun interface IamEligibility {
    fun check(message: IamMessage, snapshot: IamSnapshot, clock: IamClock): String?
}

/**
 * Everything §8.4 asks except segment rules, whose grammar is open (Q21): a message whose
 * audience needs a segment (SEGMENT, or ALL with exclusions) is skipped, failing closed. A4
 * replaces this.
 */
internal class BasicEligibility(
    private val state: IamDisplayState,
    private val consent: () -> Boolean
) : IamEligibility {

    override fun check(message: IamMessage, snapshot: IamSnapshot, clock: IamClock): String? {
        val d = message.delivery
        val config = snapshot.config
        return when {
            !config.isIAMEnabled -> "IAM is off"
            !consent() -> "no consent"
            !snapshot.isFresh(clock.deviceMs) -> "files not checked within 72 h"
            d.startAtMs != null && clock.serverMs < d.startAtMs -> "starts later"
            d.endAtMs != null && clock.serverMs >= d.endAtMs -> "ended"
            d.platforms.isNotEmpty() && PLATFORM !in d.platforms -> "not for Android"
            else -> audience(message, snapshot) ?: if (!state.allows(message.id, d.redisplay, clock.deviceMs)) {
                "redisplay limit or delay"
            } else null
        }
    }

    private fun audience(message: IamMessage, snapshot: IamSnapshot): String? {
        val a = message.delivery.audience
        return when (a.type) {
            IamAudienceType.TEST_DEVICES -> if (snapshot.config.isTestDevice) null else "not a test device"
            IamAudienceType.SPECIFIC_PEOPLE ->
                if (message.id in snapshot.config.specificPeopleMessageIds) null else "not in the specific people list"
            IamAudienceType.ALL -> if (a.excludedSegmentIds.isEmpty()) null else SEGMENTS_OPEN
            IamAudienceType.SEGMENT -> SEGMENTS_OPEN
        }
    }

    companion object {
        const val PLATFORM = "ANDROID"
        const val SEGMENTS_OPEN = "segment rules not supported yet (Q21)"
    }
}
