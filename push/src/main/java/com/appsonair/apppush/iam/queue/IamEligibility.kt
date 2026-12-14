package com.appsonair.apppush.iam.queue

import com.appsonair.apppush.iam.CachedCdnFile
import com.appsonair.apppush.iam.IamSnapshot
import com.appsonair.apppush.iam.model.IamAudienceType
import com.appsonair.apppush.iam.model.IamMessage
import com.appsonair.apppush.iam.segment.IamSegmentEvaluator
import com.appsonair.apppush.iam.segment.IamSegmentParser
import com.appsonair.apppush.iam.segment.IamSegments
import com.appsonair.apppush.iam.segment.IamUserContext

/** Times one eligibility check runs at. */
internal data class IamClock(
    /** Device wall clock, for the display counters and the 72 h limit. */
    val deviceMs: Long,
    /** Device clock corrected by the CDN `Date` offset, for `start_at` / `end_at`. */
    val serverMs: Long,
    /** Foreground time of the current Session, added to `session_total_time`. */
    val sessionElapsedMs: Long = 0
)

/** Whether a message may show now, ignoring triggers (§8.4). Null = yes; otherwise the reason. */
internal fun interface IamEligibility {
    fun check(message: IamMessage, snapshot: IamSnapshot, clock: IamClock): String?
}

/** The device facts segment rules read that are not in the snapshot. */
internal data class IamDeviceFacts(
    val tags: Map<String, String> = emptyMap(),
    val language: String = "",
    val appVersion: String = ""
)

/**
 * The full check of §8.4, in order: IAM on and consent → both files checked within 72 h →
 * schedule (server-corrected clock) → platform → every referenced segment exists (else skip,
 * WARN once) → audience → redisplay.
 *
 * Audiences (M32, M33): `ALL` minus excluded segments; `SEGMENT` when an included segment
 * matches and no excluded one does; `SPECIFIC_PEOPLE` when the message id is in
 * `specificPeopleMessageIds`; `TEST_DEVICES` on a test device. Segments are read from the
 * snapshot's saved `segment/segments.json`, again only when that file changes. Main thread only.
 */
internal class IamDeviceEligibility(
    private val state: IamDisplayState,
    private val consent: () -> Boolean,
    private val facts: () -> IamDeviceFacts = { IamDeviceFacts() },
    private val warn: (String) -> Unit = {}
) : IamEligibility {

    private var segmentsFrom: CachedCdnFile? = null
    private var segments = IamSegments.EMPTY
    private val warnedMissing = HashSet<String>()

    override fun check(message: IamMessage, snapshot: IamSnapshot, clock: IamClock): String? {
        val d = message.delivery
        val config = snapshot.config
        return when {
            !config.isIAMEnabled -> "IAM is off"
            !consent() -> "no consent"
            !snapshot.isFresh(clock.deviceMs) -> "files not checked within 72 h"
            d.startAtMs != null && clock.serverMs < d.startAtMs -> "starts later"
            d.endAtMs != null && clock.serverMs >= d.endAtMs -> "ended"
            d.platforms.isNotEmpty() && IamUserContext.PLATFORM !in d.platforms -> "not for Android"
            else -> audience(message, snapshot, clock) ?: if (!state.allows(message.id, d.redisplay, clock.deviceMs)) {
                "redisplay limit or delay"
            } else null
        }
    }

    private fun audience(message: IamMessage, snapshot: IamSnapshot, clock: IamClock): String? {
        val a = message.delivery.audience
        val config = snapshot.config
        return when (a.type) {
            IamAudienceType.TEST_DEVICES -> if (config.isTestDevice) null else "not a test device"
            IamAudienceType.SPECIFIC_PEOPLE ->
                if (message.id in config.specificPeopleMessageIds) null else "not in the specific people list"
            IamAudienceType.ALL, IamAudienceType.SEGMENT -> {
                val included = if (a.type == IamAudienceType.SEGMENT) a.segmentIds else emptyList()
                if (a.type == IamAudienceType.SEGMENT && included.isEmpty()) return "no segment to match"
                val all = segmentsOf(snapshot)
                val missing = (included + a.excludedSegmentIds).filter { all[it] == null }
                if (missing.isNotEmpty()) {
                    if (warnedMissing.add("${message.id}:${missing.joinToString()}")) {
                        warn("in-app message ${message.id} skipped: segment ${missing.joinToString()} is not in segments.json")
                    }
                    return "segment missing"
                }
                val user = userContext(snapshot, clock)
                fun matches(id: String) = IamSegmentEvaluator.matches(all[id]!!, user)
                when {
                    included.isNotEmpty() && included.none(::matches) -> "not in a segment"
                    a.excludedSegmentIds.any(::matches) -> "in an excluded segment"
                    else -> null
                }
            }
        }
    }

    private fun segmentsOf(snapshot: IamSnapshot): IamSegments {
        val file = snapshot.segments
        if (file !== segmentsFrom) {
            val problems = mutableListOf<String>()
            segments = IamSegmentParser.parse(file?.json, problems)
            segmentsFrom = file
            warnedMissing.clear()
            if (problems.isNotEmpty()) warn("segments file — ${problems.joinToString("; ")}")
        }
        return segments
    }

    private fun userContext(snapshot: IamSnapshot, clock: IamClock): IamUserContext {
        val f = facts()
        return IamUserContext(
            tags = f.tags,
            // The backend counts exclude the current Session; the device adds it (D9).
            sessionCount = snapshot.config.sessionCount + 1,
            sessionTotalTimeSec = snapshot.config.sessionTotalTimeSec + clock.sessionElapsedMs / 1000,
            language = f.language,
            appVersion = f.appVersion
        )
    }
}
