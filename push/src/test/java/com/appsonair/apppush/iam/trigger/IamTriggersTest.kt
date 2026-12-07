package com.appsonair.apppush.iam.trigger

import com.appsonair.apppush.iam.model.IamAudienceType
import com.appsonair.apppush.iam.model.IamDelivery
import com.appsonair.apppush.iam.model.IamDeliveryParser
import com.appsonair.apppush.iam.model.IamRedisplayMode
import com.appsonair.apppush.iam.model.IamStatus
import com.appsonair.apppush.iam.model.IamTriggerCondition
import com.appsonair.apppush.iam.model.IamTriggerKind
import com.appsonair.apppush.iam.model.IamTriggerOperator
import com.appsonair.apppush.iam.model.IamTriggerOperator.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A5: delivery fields, trigger evaluation and the trigger store (§4.4, §8.5). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class IamTriggersTest {

    private fun custom(property: String, op: IamTriggerOperator, value: Any? = null) =
        IamTriggerCondition(IamTriggerKind.CUSTOM, op, property, value)

    private fun timer(kind: IamTriggerKind, op: IamTriggerOperator, seconds: Double) = IamTriggerCondition(kind, op, null, seconds)

    private fun delivery(vararg groups: List<IamTriggerCondition>) = IamDelivery(triggers = groups.toList())

    private fun ctx(triggers: Map<String, Any> = emptyMap(), sessionMs: Long = 0, sinceShown: Long? = null, appOpen: Boolean = false) =
        IamTriggerContext(triggers, sessionMs, sinceShown, appOpen)

    // MARK: - Parsing

    @Test
    fun parse_readsTheWorkingShape() {
        val json = JSONObject("""
            {"status":"SCHEDULED","platforms":["android","IOS"],
             "audience":{"type":"SEGMENT","segment_ids":["s1"],"excluded_segment_ids":["s2"]},
             "triggers":[[{"kind":"CUSTOM","property":"screen","operator":"EQUAL","value":"checkout"},
                          {"kind":"SESSION_TIME","operator":"GREATER","value":30}],
                         [{"kind":"CUSTOM","property":"plan","operator":"IN","value":["gold","pro"]}]],
             "redisplay":{"mode":"LIMITED","limit":3,"delay_seconds":60},
             "priority":10,"start_at":"2026-10-20T00:00:00.000Z","end_at":"2026-10-27T00:00:00Z"}
        """)
        val d = IamDeliveryParser.parse("m", json, mutableListOf())!!
        assertEquals(IamStatus.SCHEDULED, d.status)
        assertEquals(setOf("ANDROID", "IOS"), d.platforms)
        assertEquals(IamAudienceType.SEGMENT, d.audience.type)
        assertEquals(listOf("s2"), d.audience.excludedSegmentIds)
        assertEquals(2, d.triggers.size)
        assertEquals(setOf("screen", "plan"), d.triggerKeys)
        assertEquals(IamRedisplayMode.LIMITED, d.redisplay.mode)
        assertEquals(3, d.redisplay.limit)
        assertEquals(60L, d.redisplay.delaySeconds)
        assertEquals(10, d.priority)
        assertEquals(1_792_454_400_000L, d.startAtMs)
        assertEquals(1_793_059_200_000L, d.endAtMs)
    }

    @Test
    fun parse_defaults() {
        val d = IamDeliveryParser.parse("m", JSONObject(), mutableListOf())!!
        assertTrue(d.isOnAppOpen)
        assertEquals(IamRedisplayMode.ONCE, d.redisplay.mode)
        assertEquals(0, d.priority)
        assertNull(d.startAtMs)
        assertTrue(d.platforms.isEmpty())
        assertEquals(IamAudienceType.ALL, d.audience.type)
    }

    @Test
    fun parse_failsClosedOnWhatItCannotRead() {
        fun bad(json: String) = assertNull(json, IamDeliveryParser.parse("m", JSONObject(json), mutableListOf()))
        bad("""{"triggers":[[{"kind":"TELEPORT","operator":"EQUAL","property":"a","value":1}]]}""")
        bad("""{"triggers":[[{"kind":"CUSTOM","operator":"LIKE","property":"a","value":1}]]}""")
        bad("""{"triggers":[[{"kind":"CUSTOM","operator":"EQUAL","value":1}]]}""")
        bad("""{"triggers":[[{"kind":"SESSION_TIME","operator":"EQUAL","value":5}]]}""")
        bad("""{"triggers":[[]]}""")
        bad("""{"triggers":[${(1..11).joinToString(",") { """[{"kind":"CUSTOM","property":"a","operator":"EXISTS"}]""" }}]}""")
        bad("""{"start_at":"next tuesday"}""")
        bad("""{"redisplay":{"mode":"LIMITED","limit":0}}""")
        bad("""{"audience":{"type":"FRIENDS"}}""")
        bad("""{"status":"DRAFT"}""")
    }

    // MARK: - Evaluation

    @Test
    fun noTriggers_matchOnlyTheAppOpenCheck() {
        assertTrue(IamTriggerEvaluator.evaluate(IamDelivery(), ctx(appOpen = true)).matched)
        assertFalse(IamTriggerEvaluator.evaluate(IamDelivery(), ctx(appOpen = false)).matched)
    }

    @Test
    fun orBetweenGroups_andInsideAGroup() {
        val d = delivery(
            listOf(custom("screen", EQUAL, "checkout"), custom("cart", GREATER, 2.0)),
            listOf(custom("vip", EQUAL, true))
        )
        assertFalse(IamTriggerEvaluator.evaluate(d, ctx(mapOf("screen" to "checkout"))).matched)
        assertTrue(IamTriggerEvaluator.evaluate(d, ctx(mapOf("screen" to "checkout", "cart" to 3.0))).matched)
        assertTrue(IamTriggerEvaluator.evaluate(d, ctx(mapOf("vip" to "true"))).matched)
    }

    @Test
    fun comparisons_followTheConsoleValueType() {
        fun m(c: IamTriggerCondition, v: Any?) = IamTriggerEvaluator.holds(c, ctx(if (v == null) emptyMap() else mapOf("k" to v)))
        assertTrue(m(custom("k", EQUAL, 3.0), "3"))
        assertTrue(m(custom("k", EQUAL, "3"), 3.0))
        assertTrue(m(custom("k", GREATER_OR_EQUAL, 3.0), 3.0))
        assertFalse(m(custom("k", GREATER, 3.0), "abc"))
        assertTrue(m(custom("k", NOT_EQUAL, "a"), "b"))
        assertFalse(m(custom("k", NOT_EQUAL, "a"), null))
        assertTrue(m(custom("k", EXISTS), "x"))
        assertTrue(m(custom("k", NOT_EXISTS), null))
        assertTrue(m(custom("k", IN, listOf("gold", 5.0)), 5.0))
        assertFalse(m(custom("k", IN, listOf("gold")), "silver"))
        assertTrue(m(custom("k", LESS, 10.0), 9.5))
    }

    @Test
    fun sessionTime_hasTolerance_andARecheckTime() {
        val d = delivery(listOf(timer(IamTriggerKind.SESSION_TIME, GREATER_OR_EQUAL, 30.0)))
        val early = IamTriggerEvaluator.evaluate(d, ctx(sessionMs = 10_000))
        assertFalse(early.matched)
        assertEquals(30_000 - 300 - 10_000L, early.recheckInMs)
        assertTrue(IamTriggerEvaluator.evaluate(d, ctx(sessionMs = 29_750)).matched)
    }

    @Test
    fun recheck_onlyWhenTheRestOfTheGroupHolds_andTakesTheLatestTimer() {
        val d = delivery(listOf(
            custom("screen", EQUAL, "home"),
            timer(IamTriggerKind.SESSION_TIME, GREATER, 10.0),
            timer(IamTriggerKind.MIN_TIME_SINCE, GREATER, 60.0)
        ))
        assertNull(IamTriggerEvaluator.evaluate(d, ctx(sessionMs = 0, sinceShown = 0)).recheckInMs)
        val r = IamTriggerEvaluator.evaluate(d, ctx(mapOf("screen" to "home"), sessionMs = 0, sinceShown = 0))
        assertEquals(60_000 - 300 + 1L, r.recheckInMs)
    }

    @Test
    fun minTimeSince_nothingShownYet_countsAsLongAgo() {
        val d = delivery(listOf(timer(IamTriggerKind.MIN_TIME_SINCE, GREATER, 60.0)))
        assertTrue(IamTriggerEvaluator.evaluate(d, ctx(sinceShown = null)).matched)
        val less = delivery(listOf(timer(IamTriggerKind.MIN_TIME_SINCE, LESS, 60.0)))
        assertFalse(IamTriggerEvaluator.evaluate(less, ctx(sinceShown = null)).matched)
    }

    // MARK: - Store

    @Test
    fun store_validatesValues_andReportsOnlyRealChanges() {
        val store = IamTriggerStore()
        val changes = mutableListOf<Set<String>>()
        store.addListener { changes += it }
        store.addAll(mapOf("a" to 1, "b" to "x", "bad" to listOf(1), "" to 1))
        store.add("a", 1.0) // same value
        store.add("a", 2)
        store.remove("missing")
        store.clear()
        assertEquals(listOf(setOf("a", "b"), setOf("a"), setOf("a", "b")), changes)
        assertTrue(store.snapshot().isEmpty())
    }

    @Test
    fun store_changedSince_tracksKeysSeparately() {
        val store = IamTriggerStore()
        store.add("a", 1)
        val seq = store.sequence
        store.add("b", 1)
        assertFalse(store.changedSince(setOf("a"), seq))
        assertTrue(store.changedSince(setOf("a", "b"), seq))
        store.remove("a")
        assertTrue(store.changedSince(setOf("a"), seq))
    }

    @Test
    fun parseTime_acceptsIsoAndEpoch() {
        assertNotNull(IamDeliveryParser.parseTime("2026-01-01T00:00:00Z"))
        assertEquals(1_000L, IamDeliveryParser.parseTime(1_000))
        assertNull(IamDeliveryParser.parseTime("2026-01-01"))
        assertNull(IamDeliveryParser.parseTime(JSONArray()))
    }
}
