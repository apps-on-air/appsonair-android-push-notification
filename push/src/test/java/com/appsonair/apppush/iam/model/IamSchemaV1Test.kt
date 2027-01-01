package com.appsonair.apppush.iam.model

import com.appsonair.apppush.iam.CdnResource
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The backend's v1 example and empty files (test resources `iam/v1/`) read as the SDK expects. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class IamSchemaV1Test {

    private fun fixture(name: String) =
        JSONObject(javaClass.classLoader!!.getResource("iam/v1/$name")!!.readText())

    @Test
    fun aMessageKeepsItsOwnLanguage_orTheFiles() {
        fun language(own: String) = IamMessageParser.parse(
            JSONObject("{\"id\":\"m\",\"layout\":\"HTML\",\"html\":\"<p/>\"$own}"), fileLanguage = "hi"
        ).message!!.language
        assertEquals("hi", language(""))
        assertEquals("en", language(",\"language\":\"en\"")) // no Hindi version: the default one
        assertEquals("hi", language(",\"language\":null"))
    }

    @Test
    fun emptyFiles_passTheEnvelopeCheck() {
        assertNull(CdnResource.Messages("en").validate(fixture("inapp.empty.json")))
        assertNull(CdnResource.Segments.validate(fixture("segments.empty.json")))
        assertNull(CdnResource.Messages("es").validate(fixture("inapp.example.json")))
        assertNull(CdnResource.Segments.validate(fixture("segments.example.json")))
    }

    @Test
    fun segmentsFile_isServedUnderSegmentFolder() {
        assertEquals("segment/segments.json", CdnResource.Segments.path)
    }

    @Test
    fun exampleMessages_allParse() {
        val arr = fixture("inapp.example.json").getJSONArray("messages")
        val results = (0 until arr.length()).map { IamMessageParser.parse(arr.getJSONObject(it)) }
        results.forEach { assertTrue(it.problems.toString(), it.problems.isEmpty()) }
        val (modal, banner) = results.map { it.message!! }

        assertEquals(IamLayout.MODAL, modal.layout)
        assertEquals(IamAudienceType.SEGMENT, modal.delivery.audience.type)
        assertEquals(listOf("3f7c1d52-6a0e-4c8b-9d2a-5b1e8a7c4f10"), modal.delivery.audience.segmentIds)
        assertEquals(listOf("9a2b4c6d-1e3f-4a5b-8c7d-0e1f2a3b4c5d"), modal.delivery.audience.excludedSegmentIds)
        assertEquals(10, modal.delivery.priority)
        assertEquals(IamRedisplay(IamRedisplayMode.LIMITED, 3, 86400), modal.delivery.redisplay)
        assertEquals(listOf("p1", "p2"), modal.pages)
        assertEquals(setOf("next", "shop", "help", "close"), modal.actions.keys)
        assertEquals(mapOf("screen" to "help", "vip" to true), modal.actions.getValue("help").data)

        val group = modal.delivery.triggers.single()
        assertEquals(IamTriggerCondition(IamTriggerKind.CUSTOM, IamTriggerOperator.EQUAL, "screen", "checkout"), group[0])
        // Timers carry no operator in v1: "at least 30 s".
        assertEquals(IamTriggerCondition(IamTriggerKind.SESSION_TIME, IamTriggerOperator.GREATER_OR_EQUAL, null, 30.0), group[1])

        assertEquals(IamStatus.SCHEDULED, banner.delivery.status)
        assertEquals(setOf("ANDROID"), banner.delivery.platforms)
        assertEquals(IamAudienceType.SPECIFIC_PEOPLE, banner.delivery.audience.type)
        assertEquals(IamLayout.BANNER_TOP, banner.layout)
        assertEquals(8, banner.style.autoDismissSeconds)
        assertTrue(banner.delivery.triggers.isEmpty())
    }

    @Test
    fun timerWithoutOperator_isAtLeast_andAnExplicitOperatorStillReads() {
        fun timer(json: String) = IamMessageParser.parse(
            JSONObject("""{"id":"m","status":"ACTIVE","layout":"MODAL","audience":{"type":"ALL"},"html":"<p>x</p>","triggers":[[$json]]}""")
        ).message!!.delivery.triggers.single().single()

        assertEquals(IamTriggerOperator.GREATER_OR_EQUAL, timer("""{"kind":"MIN_TIME_SINCE","value":60}""").operator)
        assertEquals(IamTriggerOperator.LESS, timer("""{"kind":"SESSION_TIME","operator":"LESS","value":60}""").operator)
    }

    @Test
    fun displayPosition_readsV1Names() {
        fun position(value: String) = IamMessageParser.parse(
            JSONObject("""{"id":"m","layout":"HTML","html":"<p>x</p>","style":{"display_position":"$value"}}""")
        ).message!!.position

        assertEquals(IamLayout.BANNER_TOP, position("TOP"))
        assertEquals(IamLayout.MODAL, position("CENTER"))
        assertEquals(IamLayout.BANNER_BOTTOM, position("BOTTOM"))
        assertEquals(IamLayout.FULL_SCREEN, position("FULL"))
    }

    @Test
    fun tapOutside_defaultsOnForACentredCardOnly() {
        // Open decision 6: judged by where it shows, so a centred custom-HTML message closes on tap outside.
        fun tapOutside(layout: String, style: JSONObject?) = IamMessageParser.parse(
            JSONObject().put("id", "m").put("layout", layout).put("html", "<p>x</p>")
                .apply { if (style != null) put("style", style) }
        ).message!!.style.dismissOnOutsideClick
        fun at(position: String) = JSONObject().put("display_position", position)

        assertTrue(tapOutside("MODAL", null))
        assertTrue(tapOutside("HTML", null))
        assertTrue(tapOutside("HTML", JSONObject()))
        assertTrue(tapOutside("HTML", at("CENTER")))
        assertFalse(tapOutside("HTML", at("TOP")))
        assertFalse(tapOutside("HTML", at("FULL")))
        assertFalse(tapOutside("BANNER_TOP", JSONObject()))
        assertFalse(tapOutside("HTML", at("CENTER").put("dismiss_on_outside_click", false)))
    }
}
