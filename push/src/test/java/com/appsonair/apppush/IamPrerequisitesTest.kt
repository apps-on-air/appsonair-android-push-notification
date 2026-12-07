package com.appsonair.apppush

import android.app.NotificationManager
import android.app.usage.StorageStatsManager
import android.content.Context
import android.os.Looper
import android.os.Process
import android.os.storage.StorageManager
import androidx.test.core.app.ApplicationProvider
import com.appsonair.apppush.services.PushApiService
import com.appsonair.apppush.services.PushSessionService
import com.appsonair.apppush.services.PushSubscriptionService
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.StorageVolumeBuilder
import java.util.UUID

/**
 * What in-app messaging needs from the push core before it can be built (A1): registration
 * without a push token, internal hooks, the device-side Session start, and consent signals.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class IamPrerequisitesTest {

    private companion object {
        val VOLUME_UUID: UUID = UUID.fromString("00000000-0000-0000-0000-0000000000a4")
        const val SUBSCRIPTION_ID = "sub-iam-1"
    }

    private lateinit var context: Context

    /** Every request the SDK made, as (method, path, body). */
    private val requests = mutableListOf<Triple<String, String, Any>>()
    private val registrations get() = requests.filter { it.first == "POST" && it.second == "subscriptions" }
    private val patches get() = requests.filter { it.first == "PATCH" }

    private val hookCalls = mutableListOf<String>()
    private val hooks = object : PushInternalListener {
        override fun onSessionStarted(startedAtMs: Long) { hookCalls += "session:$startedAtMs" }
        override fun onSubscriptionResponse(body: JSONObject) { hookCalls += "response:${body.optString("subscriptionId")}" }
        override fun onSubscriptionIdChanged(previous: String?, current: String?) { hookCalls += "id:$previous->$current" }
        override fun onIdentityChanged(externalId: String?) { hookCalls += "identity:$externalId" }
        override fun onConsentChanged(granted: Boolean) { hookCalls += "consent:$granted" }
    }

    private var now = 1_000_000L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()

        val storageManager = context.getSystemService(Context.STORAGE_SERVICE) as StorageManager
        shadowOf(storageManager).addStorageVolume(
            StorageVolumeBuilder("primary", context.filesDir, "Internal storage", Process.myUserHandle(), "mounted")
                .setIsPrimary(true).setFsUuid(VOLUME_UUID.toString()).build()
        )
        val storageStats = context.getSystemService(Context.STORAGE_STATS_SERVICE) as StorageStatsManager
        listOf(VOLUME_UUID, StorageManager.UUID_DEFAULT).forEach {
            shadowOf(storageStats).setStorageDeviceFreeAndTotalBytes(it, 512L * 1024 * 1024, 1024L * 1024 * 1024)
        }
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(
                context,
                FirebaseOptions.Builder()
                    .setApplicationId("1:000000000000:android:0000000000000000")
                    .setApiKey("test-api-key")
                    .setProjectId("appsonair-test")
                    .build()
            )
        }

        PushApiService.transport = { method, path, body, onResult ->
            requests += Triple(method, path, body)
            if (method == "POST" && path == "subscriptions") {
                onResult(PushApiService.Result.Success(JSONObject().put("subscriptionId", SUBSCRIPTION_ID), 200))
            } else {
                onResult(PushApiService.Result.Success(JSONObject()))
            }
        }

        AppPushService.initialize(context)
        shadowOf(Looper.getMainLooper()).idle()

        // A fresh installation with no push token yet.
        AppPushService.storage.prefs.edit().clear().commit()
        AppPushService.subscriptionId = null
        AppPushService.externalId = null
        AppPushService.consentRequired = false
        AppPushService.consentGiven = false
        PushSessionService.foregroundedThisProcess = false
        PushSessionService.clock = { now }
        setNotificationsEnabled(true)
        requests.clear()
        hookCalls.clear()
        PushInternalHooks.add(hooks)
    }

    @After
    fun tearDown() {
        PushInternalHooks.remove(hooks)
        PushApiService.transport = null
        PushSessionService.clock = { System.currentTimeMillis() }
        AppPushService.storage.prefs.edit().clear().commit()
    }

    private fun setNotificationsEnabled(enabled: Boolean) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        shadowOf(manager).setNotificationsEnabled(enabled)
    }

    // MARK: - P1, registration without a push token

    @Test
    fun noToken_registersWithEmptyTokenAndEnabledFalse() {
        PushSubscriptionService.register(context, "no token")

        val body = registrations.single().third as JSONObject
        assertEquals("", body.getString("push_token"))
        // Permission is granted, but there is nothing to deliver to yet.
        assertEquals(false, body.getBoolean("enabled"))
        assertEquals(SUBSCRIPTION_ID, AppPushService.subscriptionId)
        assertTrue(PushSubscriptionService.hasTokenlessSubscription())
    }

    @Test
    fun tokenAfterTokenlessRegistration_patchesTokenAndEnabledInsteadOfReregistering() {
        PushSubscriptionService.register(context, "no token")
        requests.clear()

        AppPushService.handleFcmToken("fcm-token-late")

        assertTrue("expected no second registration, got $requests", registrations.isEmpty())
        val bodies = patches.map { it.third as JSONObject }
        assertEquals(listOf("subscriptions/$SUBSCRIPTION_ID", "subscriptions/$SUBSCRIPTION_ID"), patches.map { it.second })
        assertEquals("fcm-token-late", bodies[0].getString("push_token"))
        assertEquals(true, bodies[1].getBoolean("enabled"))
        assertFalse(PushSubscriptionService.hasTokenlessSubscription())
    }

    @Test
    fun withToken_registersWithTokenAsBefore() {
        AppPushService.storage.saveFcmToken("fcm-token-1")

        AppPushService.handleFcmToken("fcm-token-1")

        val body = registrations.single().third as JSONObject
        assertEquals("fcm-token-1", body.getString("push_token"))
        assertEquals(true, body.getBoolean("enabled"))
        assertFalse(PushSubscriptionService.hasTokenlessSubscription())
    }

    // MARK: - P12, hooks

    @Test
    fun registration_raisesIdChangeThenResponse() {
        PushSubscriptionService.register(context, "no token")

        assertEquals(listOf("id:null->$SUBSCRIPTION_ID", "response:$SUBSCRIPTION_ID"), hookCalls)
    }

    @Test
    fun sameIdOnReregistration_raisesOnlyTheResponse() {
        PushSubscriptionService.register(context, "first")
        hookCalls.clear()

        PushSubscriptionService.register(context, "second")

        assertEquals(listOf("response:$SUBSCRIPTION_ID"), hookCalls)
    }

    @Test
    fun loginAndLogout_raiseIdentityChanges() {
        AppPushService.subscriptionId = SUBSCRIPTION_ID

        AppPushService.login("user-7")
        AppPushService.logout()

        assertEquals("identity:user-7", hookCalls[0])
        assertTrue(hookCalls.contains("identity:null"))
        // Logout deletes the subscription, then registers a new one.
        assertTrue(hookCalls.contains("id:$SUBSCRIPTION_ID->null"))
    }

    @Test
    fun throwingListener_doesNotStopTheOthers() {
        val thrower = object : PushInternalListener {
            override fun onIdentityChanged(externalId: String?) = throw IllegalStateException("boom")
        }
        PushInternalHooks.remove(hooks)
        PushInternalHooks.add(thrower)
        PushInternalHooks.add(hooks)
        try {
            AppPushService.login("user-8")
        } finally {
            PushInternalHooks.remove(thrower)
        }

        assertEquals(listOf("identity:user-8"), hookCalls)
    }

    // MARK: - P3, Session decided on the device

    @Test
    fun firstForeground_startsSessionEvenOffline() {
        PushSessionService.handleForeground()

        assertEquals(listOf("session:$now"), hookCalls)
        assertEquals(now, PushSessionService.sessionStartedAtMs)
        // No subscription and no stale session: the device decided alone, no request needed.
        assertTrue(requests.isEmpty())
    }

    @Test
    fun shortBackground_keepsTheSession() {
        PushSessionService.handleForeground()
        val started = now
        PushSessionService.handleBackground()
        now += 30_000

        PushSessionService.handleForeground()

        assertEquals(listOf("session:$started"), hookCalls)
        assertEquals(started, PushSessionService.sessionStartedAtMs)
    }

    @Test
    fun longBackground_startsANewSession() {
        PushSessionService.handleForeground()
        PushSessionService.handleBackground()
        now += 30_001

        PushSessionService.handleForeground()

        assertEquals(2, hookCalls.count { it.startsWith("session:") })
        assertEquals(now, PushSessionService.sessionStartedAtMs)
    }

    // MARK: - P6, consent

    @Test
    fun consent_signalsOnlyWhenTheEffectiveValueChanges() {
        assertTrue(AppPushService.hasConsent)

        AppPushService.consentRequired = true   // now withheld
        AppPushService.consentGiven = true      // given
        AppPushService.consentGiven = true      // no change
        AppPushService.consentGiven = false     // withdrawn
        AppPushService.consentRequired = false  // no longer needed

        assertEquals(listOf("consent:false", "consent:true", "consent:false", "consent:true"), hookCalls)
    }

    // MARK: - P11, resumed Activity

    @Test
    fun resumedActivity_isClearedOnPause() {
        val controller = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).setup()
        assertEquals(controller.get(), AppPushService.resumedActivity)

        controller.pause()
        assertNull(AppPushService.resumedActivity)
        // The permission flow still finds the paused Activity.
        assertEquals(controller.get(), AppPushService.currentActivity)

        controller.resume()
        assertEquals(controller.get(), AppPushService.resumedActivity)

        controller.pause().stop().destroy()
        assertNull(AppPushService.resumedActivity)
    }
}
