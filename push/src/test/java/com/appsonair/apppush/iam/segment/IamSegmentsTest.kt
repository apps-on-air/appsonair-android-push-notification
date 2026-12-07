package com.appsonair.apppush.iam.segment

import com.appsonair.apppush.iam.CachedCdnFile
import com.appsonair.apppush.iam.CdnFileMeta
import com.appsonair.apppush.iam.IamSnapshot
import com.appsonair.apppush.iam.IamSubscriptionConfig
import com.appsonair.apppush.iam.model.IamAudience
import com.appsonair.apppush.iam.model.IamAudienceType
import com.appsonair.apppush.iam.model.IamDelivery
import com.appsonair.apppush.iam.model.IamLayout
import com.appsonair.apppush.iam.model.IamMessage
import com.appsonair.apppush.iam.model.IamStyle
import com.appsonair.apppush.iam.model.IamTriggerOperator
import com.appsonair.apppush.iam.queue.IamClock
import com.appsonair.apppush.iam.queue.IamDeviceEligibility
import com.appsonair.apppush.iam.queue.IamDeviceFacts
import com.appsonair.apppush.iam.queue.IamDisplayState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class IamSegmentsTest {

    private val gold = "3f7c1d52-6a0e-4c8b-9d2a-5b1e8a7c4f10"
    private val spanishAndroid = "9a2b4c6d-1e3f-4a5b-8c7d-0e1f2a3b4c5d"

    private fun fixture(name: String) = JSONObject(javaClass.classLoader!!.getResource("iam/v1/$name")!!.readText())

    private fun exampleSegments(): IamSegments {
        val problems = mutableListOf<String>()
        return IamSegmentParser.parse(fixture("segments.example.json"), problems).also {
            assertTrue(problems.toString(), problems.isEmpty())
        }
    }

    private fun parseOne(condition: String): IamSegment? =
        IamSegmentParser.parse(JSONObject("""{"v":1,"segments":[{"id":"s","rules":[[$condition]]}]}"""), mutableListOf())["s"]

    // MARK: - Parser

    @Test
    fun parse_exampleFile() {
        val s = exampleSegments()
        assertEquals(setOf(gold, spanishAndroid), s.byId.keys)
        val g = s[gold]!!
        assertEquals(2, g.rules.size)
        assertEquals(IamSegmentCondition(IamSegmentAttribute.TAG, IamTriggerOperator.EQUAL, "plan", "gold"), g.rules[0][0])
        assertEquals(IamSegmentCondition(IamSegmentAttribute.SESSION_COUNT, IamTriggerOperator.GREATER_OR_EQUAL, null, 5.0), g.rules[0][1])
        assertEquals(IamSegmentCondition(IamSegmentAttribute.TAG, IamTriggerOperator.EXISTS, "vip"), g.rules[1][0])
        assertEquals(listOf("es", "pt"), s[spanishAndroid]!!.rules[0][0].value)
    }

    @Test
    fun parse_emptyFile_andNoFile() {
        assertTrue(IamSegmentParser.parse(fixture("segments.empty.json"), mutableListOf()).byId.isEmpty())
        assertTrue(IamSegmentParser.parse(null, mutableListOf()).byId.isEmpty())
    }

    @Test
    fun parse_dropsSegmentsThatBreakTheSchema() {
        assertNull(parseOne("""{"attribute":"tag","operator":"EQUAL","value":"x"}"""))                 // tag without key
        assertNull(parseOne("""{"attribute":"language","key":"k","operator":"EQUAL","value":"x"}"""))   // key on non-tag
        assertNull(parseOne("""{"attribute":"language","operator":"EXISTS"}"""))                        // presence on non-tag
        assertNull(parseOne("""{"attribute":"tag","key":"k","operator":"EXISTS","value":"x"}"""))       // presence with value
        assertNull(parseOne("""{"attribute":"tag","key":"k","operator":"IN","value":"x"}"""))           // IN without list
        assertNull(parseOne("""{"attribute":"tag","key":"k","operator":"EQUAL","value":["x"]}"""))      // list without IN
        assertNull(parseOne("""{"attribute":"country","operator":"EQUAL","value":"x"}"""))              // unknown attribute
        assertNull(parseOne("""{"attribute":"tag","key":"k","operator":"LIKE","value":"x"}"""))         // unknown operator
        assertNull(IamSegmentParser.parse(JSONObject("""{"segments":[{"id":"s","rules":[]}]}"""), mutableListOf())["s"])
    }

    // MARK: - Evaluator

    @Test
    fun evaluate_exampleSegments() {
        val s = exampleSegments()
        val base = IamUserContext(language = "en", appVersion = "1.0")
        assertTrue(IamSegmentEvaluator.matches(s[gold]!!, base.copy(tags = mapOf("plan" to "gold"), sessionCount = 5)))
        assertFalse(IamSegmentEvaluator.matches(s[gold]!!, base.copy(tags = mapOf("plan" to "gold"), sessionCount = 4)))
        assertTrue(IamSegmentEvaluator.matches(s[gold]!!, base.copy(tags = mapOf("vip" to ""))))
        assertFalse(IamSegmentEvaluator.matches(s[gold]!!, base))

        assertTrue(IamSegmentEvaluator.matches(s[spanishAndroid]!!, base.copy(language = "es-mx")))
        assertTrue(IamSegmentEvaluator.matches(s[spanishAndroid]!!, base.copy(language = "pt")))
        assertFalse(IamSegmentEvaluator.matches(s[spanishAndroid]!!, base.copy(language = "fr")))
    }

    @Test
    fun language_regionValueMatchesOnlyThatRegion() {
        fun lang(value: String, device: String) = IamSegmentEvaluator.holds(
            IamSegmentCondition(IamSegmentAttribute.LANGUAGE, IamTriggerOperator.EQUAL, value = value), IamUserContext(language = device)
        )
        assertTrue(lang("pt-BR", "pt-br"))
        assertFalse(lang("pt-br", "pt"))
        assertFalse(lang("pt-br", "pt-pt"))
    }

    @Test
    fun appVersion_comparesNumbersPartByPart() {
        fun v(op: IamTriggerOperator, value: Any, device: String) = IamSegmentEvaluator.holds(
            IamSegmentCondition(IamSegmentAttribute.APP_VERSION, op, value = value), IamUserContext(appVersion = device)
        )
        assertTrue(v(IamTriggerOperator.GREATER, "1.9", "1.10.0"))
        assertTrue(v(IamTriggerOperator.EQUAL, "1.2", "1.2.0"))
        assertTrue(v(IamTriggerOperator.GREATER_OR_EQUAL, 2.0, "2.0.1-beta"))
        assertTrue(v(IamTriggerOperator.LESS, "3", "2.99"))
        assertTrue(v(IamTriggerOperator.IN, listOf("1.0", "1.1"), "1.1"))
        assertFalse(v(IamTriggerOperator.GREATER, "1.0", "dev"))
        assertTrue(v(IamTriggerOperator.EQUAL, "dev", "dev"))
        assertFalse(v(IamTriggerOperator.EQUAL, "1.0", ""))
    }

    @Test
    fun platform_andSessionTime() {
        assertTrue(IamSegmentEvaluator.holds(
            IamSegmentCondition(IamSegmentAttribute.PLATFORM, IamTriggerOperator.EQUAL, value = "android"), IamUserContext()
        ))
        assertFalse(IamSegmentEvaluator.holds(
            IamSegmentCondition(IamSegmentAttribute.PLATFORM, IamTriggerOperator.IN, value = listOf("IOS")), IamUserContext()
        ))
        assertTrue(IamSegmentEvaluator.holds(
            IamSegmentCondition(IamSegmentAttribute.SESSION_TOTAL_TIME, IamTriggerOperator.GREATER, value = 60.0),
            IamUserContext(sessionTotalTimeSec = 61)
        ))
    }

    // MARK: - Eligibility

    private val warnings = mutableListOf<String>()
    private var facts = IamDeviceFacts(language = "en", appVersion = "1.0")
    private val eligibility = IamDeviceEligibility(IamDisplayState(null), consent = { true }, facts = { facts }, warn = { warnings += it })
    private val now = 1_800_000_000_000L

    private fun snapshot(config: IamSubscriptionConfig = IamSubscriptionConfig(isIAMEnabled = true)): IamSnapshot {
        val meta = CdnFileMeta("cdn", null, null, "x", now)
        val segments = CachedCdnFile(ByteArray(0), fixture("segments.example.json"), meta)
        val messages = CachedCdnFile(ByteArray(0), JSONObject(), meta)
        return IamSnapshot(config, segments, messages, "en")
    }

    private fun message(audience: IamAudience) = IamMessage(
        "m", IamLayout.MODAL, IamStyle(), "<p/>", emptyList(), emptyMap(), delivery = IamDelivery(audience = audience)
    )

    private fun check(audience: IamAudience, snap: IamSnapshot = snapshot(), sessionMs: Long = 0) =
        eligibility.check(message(audience), snap, IamClock(now, now, sessionMs))

    @Test
    fun segmentAudience_includedMatches_andExcludedWins() {
        val seg = IamAudience(IamAudienceType.SEGMENT, listOf(gold), listOf(spanishAndroid))
        assertEquals("not in a segment", check(seg))
        facts = facts.copy(tags = mapOf("vip" to "1"))
        assertNull(check(seg))
        facts = facts.copy(language = "es")
        assertEquals("in an excluded segment", check(seg))
    }

    @Test
    fun allAudience_minusExcluded() {
        val all = IamAudience(IamAudienceType.ALL, excludedSegmentIds = listOf(spanishAndroid))
        assertNull(check(all))
        facts = facts.copy(language = "pt-br")
        assertEquals("in an excluded segment", check(all))
    }

    @Test
    fun missingSegment_skipsAndWarnsOnce() {
        val seg = IamAudience(IamAudienceType.SEGMENT, listOf("nope"))
        val snap = snapshot()
        assertEquals("segment missing", check(seg, snap))
        assertEquals("segment missing", check(seg, snap))
        assertEquals(1, warnings.size)
        assertTrue(warnings.single().contains("nope"))
        assertEquals("segment missing", check(IamAudience(IamAudienceType.ALL, excludedSegmentIds = listOf("nope")), snap))
        // A new segments file may fix it, so it warns again.
        assertEquals("segment missing", check(seg, snapshot()))
        assertEquals(2, warnings.size)
    }

    @Test
    fun sessionTotalTime_includesTheCurrentSession() {
        val json = JSONObject("""{"v":1,"segments":[{"id":"t","rules":[[{"attribute":"session_total_time","operator":"GREATER_OR_EQUAL","value":100}]]}]}""")
        val meta = CdnFileMeta("cdn", null, null, "x", now)
        val snap = snapshot(IamSubscriptionConfig(isIAMEnabled = true, sessionTotalTimeSec = 90))
            .copy(segments = CachedCdnFile(ByteArray(0), json, meta))
        val seg = IamAudience(IamAudienceType.SEGMENT, listOf("t"))
        assertEquals("not in a segment", check(seg, snap, sessionMs = 9_000))
        assertNull(check(seg, snap, sessionMs = 10_000))
    }
}
