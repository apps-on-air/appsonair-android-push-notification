package com.appsonair.apppush.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** P2: which HTTP failures are worth retrying, and how long `Retry-After` asks us to wait. */
class RetryAfterTest {

    @Test
    fun throttleAndTimeoutCodes_areRetryable() {
        listOf(408, 425, 429, 500, 502, 503).forEach { assertTrue("$it", PushApiService.isRetryable(it)) }
    }

    @Test
    fun otherClientErrors_arePermanent() {
        listOf(400, 401, 403, 404, 409, 422).forEach { assertFalse("$it", PushApiService.isRetryable(it)) }
    }

    @Test
    fun deltaSeconds() {
        assertEquals(120_000L, PushApiService.parseRetryAfterMs("120"))
        assertEquals(0L, PushApiService.parseRetryAfterMs(" 0 "))
    }

    @Test
    fun httpDate() {
        // Wed, 21 Oct 2015 07:28:00 GMT
        val date = 1445412480000L
        assertEquals(30_000L, PushApiService.parseRetryAfterMs("Wed, 21 Oct 2015 07:28:00 GMT", nowMs = date - 30_000))
        // Already passed: retry now.
        assertEquals(0L, PushApiService.parseRetryAfterMs("Wed, 21 Oct 2015 07:28:00 GMT", nowMs = date + 5_000))
    }

    @Test
    fun missingOrUnreadable_isNull() {
        assertNull(PushApiService.parseRetryAfterMs(null))
        assertNull(PushApiService.parseRetryAfterMs(""))
        assertNull(PushApiService.parseRetryAfterMs("-5"))
        assertNull(PushApiService.parseRetryAfterMs("soon"))
    }
}
