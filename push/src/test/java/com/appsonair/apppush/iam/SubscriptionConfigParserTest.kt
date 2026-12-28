package com.appsonair.apppush.iam

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** A2: the Subscription response's IAM fields are read strictly, one field at a time (§4.5). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SubscriptionConfigParserTest {

    private val now = 1_765_000_000_000L

    private fun full() = JSONObject()
        .put("subscriptionId", "sub-1")
        .put("isInAppMessagingEnabled", true)
        .put("isPushEnabled", false)
        .put("cdnDomains", JSONArray(listOf("blob.appsonair.com", "blob-sg.appsonair.com")))
        .put("sessionCount", 42)
        .put("sessionTotalTime", 18350)
        .put("isTestDevice", true)
        .put("specificPeopleMessageIds", JSONArray(listOf("m-1", "m-2")))

    private val previous = IamSubscriptionConfig(
        isIAMEnabled = false,
        isPushEnabled = true,
        cdnDomains = listOf("old.appsonair.com"),
        sessionCount = 7,
        sessionTotalTimeSec = 100,
        isTestDevice = false,
        specificPeopleMessageIds = setOf("old"),
        receivedAtMs = 1
    )

    @Test
    fun validResponse_readsEveryField() {
        val result = SubscriptionConfigParser.parse(full(), previous, now)

        assertEquals(emptyList<String>(), result.warnings)
        with(result.config) {
            assertTrue(isIAMEnabled)
            assertFalse(isPushEnabled)
            assertEquals(listOf("blob.appsonair.com", "blob-sg.appsonair.com"), cdnDomains)
            assertEquals(42L, sessionCount)
            assertEquals(18350L, sessionTotalTimeSec)
            assertTrue(isTestDevice)
            assertEquals(setOf("m-1", "m-2"), specificPeopleMessageIds)
            assertEquals(now, receivedAtMs)
        }
    }

    @Test
    fun oldBackendWithoutIamFields_keepsEverything() {
        val result = SubscriptionConfigParser.parse(JSONObject().put("subscriptionId", "sub-1"), previous, now)

        assertEquals(previous.copy(receivedAtMs = now), result.config)
        assertEquals(7, result.warnings.size)
    }

    @Test
    fun firstInstallWithoutIamFields_staysOff() {
        val result = SubscriptionConfigParser.parse(JSONObject(), IamSubscriptionConfig(), now)

        assertFalse(result.config.isIAMEnabled)
        assertTrue(result.config.cdnDomains.isEmpty())
    }

    @Test
    fun wrongTypes_areNotCoerced_andKeepThePreviousValue() {
        val body = full()
            .put("isInAppMessagingEnabled", "true")
            .put("sessionCount", "42")
            .put("sessionTotalTime", -5)
            .put("isTestDevice", 1)
            .put("cdnDomains", "blob.appsonair.com")
            .put("specificPeopleMessageIds", JSONObject())

        val result = SubscriptionConfigParser.parse(body, previous, now)

        assertEquals(previous.copy(isPushEnabled = false, receivedAtMs = now), result.config)
        assertEquals(6, result.warnings.size)
    }

    @Test
    fun fractionalCount_isRejected_integralDoubleAccepted() {
        val result = SubscriptionConfigParser.parse(
            full().put("sessionCount", 4.5).put("sessionTotalTime", 60.0), previous, now
        )
        assertEquals(7L, result.config.sessionCount)
        assertEquals(60L, result.config.sessionTotalTimeSec)
    }

    @Test
    fun domains_areSanitisedDedupedAndOrderKept() {
        val body = full().put(
            "cdnDomains",
            JSONArray(
                listOf(
                    "Blob.AppsOnAir.com", "https://evil.example.com", "blob.appsonair.com",
                    "blob-eu.appsonair.com:8443", "10.0.0.1", "localhost", "", 5, "blob-sg.appsonair.com"
                )
            )
        )

        val result = SubscriptionConfigParser.parse(body, previous, now)

        assertEquals(listOf("blob.appsonair.com", "blob-sg.appsonair.com"), result.config.cdnDomains)
        assertEquals(6, result.warnings.size)
    }

    @Test
    fun domains_mayCarryAPathPrefix_whosePathCaseIsKept() {
        val body = full().put(
            "cdnDomains",
            JSONArray(listOf("AppsOnAir-Local.b-cdn.net/App-Details/", "cdn.appsonair.com/a/../b", "cdn.appsonair.com/a?x=1"))
        )

        val result = SubscriptionConfigParser.parse(body, previous, now)

        assertEquals(listOf("appsonair-local.b-cdn.net/App-Details"), result.config.cdnDomains)
        assertEquals(2, result.warnings.size)
    }

    @Test
    fun noValidDomain_keepsThePreviousList() {
        val body = full().put("cdnDomains", JSONArray(listOf("http://x", "")))
        assertEquals(listOf("old.appsonair.com"), SubscriptionConfigParser.parse(body, previous, now).config.cdnDomains)

        val empty = full().put("cdnDomains", JSONArray())
        assertEquals(listOf("old.appsonair.com"), SubscriptionConfigParser.parse(empty, previous, now).config.cdnDomains)
    }

    @Test
    fun domains_areCapped() {
        val many = (1..15).map { "cdn$it.appsonair.com" }
        val result = SubscriptionConfigParser.parse(full().put("cdnDomains", JSONArray(many)), previous, now)
        assertEquals(many.take(SubscriptionConfigParser.MAX_CDN_DOMAINS), result.config.cdnDomains)
    }

    @Test
    fun emptySpecificPeopleList_isValid_andClearsTheOldOne() {
        val result = SubscriptionConfigParser.parse(full().put("specificPeopleMessageIds", JSONArray()), previous, now)
        assertEquals(emptySet<String>(), result.config.specificPeopleMessageIds)
    }

    // MARK: - IamConfigStore

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun store_roundTripsTheConfig() {
        val store = IamConfigStore(context, "app-1")
        val config = SubscriptionConfigParser.parse(full(), previous, now).config

        assertTrue(store.save(config))

        assertEquals(config, IamConfigStore(context, "app-1").load())
    }

    @Test
    fun store_roundTripsANeverReceivedConfig() {
        val store = IamConfigStore(context, "app-1")
        store.save(IamSubscriptionConfig(receivedAtMs = now))
        assertEquals(IamSubscriptionConfig(receivedAtMs = now), store.load())
    }

    @Test
    fun store_ignoresAnotherAppsConfig() {
        IamConfigStore(context, "app-1").save(previous)
        assertNull(IamConfigStore(context, "app-2").load())
    }

    @Test
    fun store_ignoresADamagedFile() {
        val store = IamConfigStore(context, "app-1")
        store.save(previous)
        File(IamConfigStore.dir(context), "config.json").writeText("{\"appId\":\"app-1\",\"isIAMEnabled\":")
        assertNull(store.load())
    }

    @Test
    fun store_isInNoBackupDir() {
        assertEquals(File(context.noBackupFilesDir, "appsonair_iam"), IamConfigStore.dir(context))
    }
}
