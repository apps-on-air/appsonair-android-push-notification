package com.appsonair.apppush.iam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CdnDomainTest {

    @Test
    fun bareHost_isLowerCased() {
        assertEquals("cdn.appsonair.com", CdnDomain.normalize(" CDN.AppsOnAir.com "))
    }

    @Test
    fun pathPrefix_isKept_withItsCase_andWithoutTrailingSlashes() {
        assertEquals("appsonair-local.b-cdn.net/app-details", CdnDomain.normalize("appsonair-local.b-cdn.net/app-details/"))
        assertEquals("cdn.appsonair.com/A/b_c/d.e~f", CdnDomain.normalize("CDN.appsonair.com/A/b_c/d.e~f"))
    }

    @Test
    fun anythingButAHostAndSafePath_isRejected() {
        listOf(
            null, "", "/", "https://cdn.appsonair.com", "cdn.appsonair.com:8443", "localhost", "10.0.0.1",
            "cdn.appsonair.com/a/../b", "cdn.appsonair.com/./a", "cdn.appsonair.com//a", "cdn.appsonair.com/a?x=1",
            "cdn.appsonair.com/a#f", "cdn.appsonair.com/a%2fb", "cdn.appsonair.com/a b", "user@cdn.appsonair.com",
            "cdn.appsonair.com/" + List(9) { "s" }.joinToString("/")
        ).forEach { assertNull("should reject $it", CdnDomain.normalize(it)) }
    }

    @Test
    fun sanitize_dedupesAfterNormalising_andKeepsOrder() {
        assertEquals(
            listOf("b.appsonair.com/x", "a.appsonair.com"),
            CdnDomain.sanitize(listOf("B.appsonair.com/x/", "bad", "a.appsonair.com", "b.appsonair.com/x"))
        )
    }
}
