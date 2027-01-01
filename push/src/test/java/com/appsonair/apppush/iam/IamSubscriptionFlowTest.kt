package com.appsonair.apppush.iam

import android.app.usage.StorageStatsManager
import android.content.Context
import android.os.Looper
import android.os.Process
import android.os.storage.StorageManager
import androidx.test.core.app.ApplicationProvider
import com.appsonair.apppush.AppPushService
import com.appsonair.apppush.PushUser
import com.appsonair.apppush.services.PushApiService
import com.appsonair.apppush.services.PushSubscriptionService
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.StorageVolumeBuilder
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Executor

/**
 * A2 end to end: a registration response reaches IamController, which applies, saves and
 * reports the config; tags replace the local ones; failed registrations retry with backoff.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class IamSubscriptionFlowTest {

    private companion object {
        val VOLUME_UUID: UUID = UUID.fromString("00000000-0000-0000-0000-0000000000a5")
    }

    private lateinit var context: Context
    private val registrations = mutableListOf<JSONObject>()

    /** Answers to the next registrations, in order; the last one repeats. */
    private val answers = mutableListOf<PushApiService.Result>()

    /** Runs right after the POST is recorded, before it is answered: the request is "in flight". */
    private var whileInFlight: (() -> Unit)? = null

    private val applied = mutableListOf<Pair<IamSubscriptionConfig, IamSubscriptionConfig>>()
    private val configListener = IamConfigListener { previous, current -> applied += previous to current }

    private fun response(iamEnabled: Boolean, tags: Any? = null) = JSONObject()
        .put("subscriptionId", "sub-1")
        .put("isInAppMessagingEnabled", iamEnabled)
        .put("isPushEnabled", true)
        .put("cdnDomains", JSONArray(listOf("blob.appsonair.com", "blob-sg.appsonair.com")))
        .put("sessionCount", 3)
        .put("sessionTotalTime", 120)
        .put("isTestDevice", true)
        .put("specificPeopleMessageIds", JSONArray(listOf("m-9")))
        .apply { if (tags != null) put("tags", tags) }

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
            if (method == "POST" && path == "subscriptions") {
                registrations += body as JSONObject
                whileInFlight?.invoke()
                val answer = if (answers.size > 1) answers.removeAt(0) else answers.firstOrNull()
                onResult(answer ?: PushApiService.Result.Success(response(true), 200))
            } else {
                onResult(PushApiService.Result.Success(JSONObject()))
            }
        }

        IamController.resetForTests()
        IamController.executor = Executor { it.run() }
        IamController.clock = { 5_000L }
        IamConfigStore.dir(context).deleteRecursively()

        AppPushService.initialize(context)
        shadowOf(Looper.getMainLooper()).idle()

        AppPushService.storage.prefs.edit().clear().commit()
        AppPushService.storage.saveFcmToken("fcm-token-1")
        AppPushService.subscriptionId = null
        AppPushService.tags.clear()
        registrations.clear()
        answers.clear()
        whileInFlight = null
        IamController.addConfigListener(configListener)
    }

    @After
    fun tearDown() {
        PushApiService.transport = null
        IamController.resetForTests()
        AppPushService.storage.prefs.edit().clear().commit()
    }

    // MARK: - The user leaves

    @Test
    fun logoutOrAnotherLogin_forgetsTheMessagesPickedForTheUser_onDiskToo() {
        for (leave in listOf({ AppPushService.logout() }, { AppPushService.login("user-b") })) {
            AppPushService.login("user-a")
            IamController.onSubscriptionResponse(response(true))
            AppPushService.login("user-a") // the same user: nothing changes
            assertEquals(setOf("m-9"), IamController.config.specificPeopleMessageIds)
            AppPushService.subscriptionId = null // no request: only what the phone does by itself
            leave()
            assertTrue(IamController.config.specificPeopleMessageIds.isEmpty())
            assertTrue(IamConfigStore(context, AppPushService.appId).load()!!.specificPeopleMessageIds.isEmpty())
            assertTrue(IamController.config.isTestDevice)
        }
    }

    @Test
    fun answerForAUserWhoLeftMeanwhile_doesNotBringTheirMessagesBack() {
        AppPushService.login("user-a")
        whileInFlight = { whileInFlight = null; AppPushService.login("user-b") }
        PushSubscriptionService.register(context, "test")
        assertTrue(IamController.config.isIAMEnabled)
        assertTrue(IamController.config.specificPeopleMessageIds.isEmpty())
    }

    // MARK: - Config applied, saved, reported

    @Test
    fun registration_appliesAndReportsTheConfig() {
        PushSubscriptionService.register(context, "test")

        val config = IamController.config
        assertTrue(config.isIAMEnabled)
        assertEquals(listOf("blob.appsonair.com", "blob-sg.appsonair.com"), config.cdnDomains)
        assertTrue(config.isTestDevice)
        assertEquals(setOf("m-9"), config.specificPeopleMessageIds)
        assertEquals(3L, config.sessionCount)
        assertEquals(5_000L, config.receivedAtMs)

        val (previous, current) = applied.single()
        assertFalse(previous.isReceived)
        assertEquals(config, current)
    }

    @Test
    fun savedConfig_isLoadedOnTheNextStart_beforeAnyRegistration() {
        PushSubscriptionService.register(context, "test")
        val saved = IamController.config

        // A new process: the controller starts empty and reads the file.
        IamController.resetForTests()
        IamController.executor = Executor { it.run() }
        IamController.start(context, AppPushService.appId)

        assertEquals(saved, IamController.config)
    }

    @Test
    fun turnedOff_keepsTheDomainsAndReportsTheTransition() {
        answers += PushApiService.Result.Success(response(true), 200)
        answers += PushApiService.Result.Success(response(false), 200)
        PushSubscriptionService.register(context, "launch 1")
        PushSubscriptionService.register(context, "launch 2")

        val (previous, current) = applied.last()
        assertTrue(previous.isIAMEnabled)
        assertFalse(current.isIAMEnabled)
        assertEquals(previous.cdnDomains, current.cdnDomains)
    }

    @Test
    fun invalidField_keepsTheLastSavedValue() {
        answers += PushApiService.Result.Success(response(true), 200)
        answers += PushApiService.Result.Success(response(true).put("cdnDomains", "nope").put("isInAppMessagingEnabled", "false"), 200)
        PushSubscriptionService.register(context, "launch 1")
        PushSubscriptionService.register(context, "launch 2")

        assertTrue(IamController.config.isIAMEnabled)
        assertEquals(listOf("blob.appsonair.com", "blob-sg.appsonair.com"), IamController.config.cdnDomains)
    }

    @Test
    fun failedRegistration_keepsTheSavedConfig() {
        PushSubscriptionService.register(context, "launch 1")
        val before = IamController.config
        answers += PushApiService.Result.Failure("HTTP 400", false, 400)

        PushSubscriptionService.register(context, "launch 2")

        assertEquals(before, IamController.config)
    }

    // MARK: - Tags (M28)

    @Test
    fun responseTags_replaceTheLocalTags() {
        AppPushService.tags["stale"] = "x"
        answers += PushApiService.Result.Success(
            response(true, JSONObject().put("plan", "gold").put("level", 3).put("vip", true).put("bad", JSONObject())),
            200
        )

        PushSubscriptionService.register(context, "test")

        assertEquals(mapOf("plan" to "gold", "level" to "3", "vip" to "true"), AppPushService.tags.toMap())
    }

    @Test
    fun noTagsField_leavesTheLocalTags() {
        AppPushService.tags["keep"] = "1"
        PushSubscriptionService.register(context, "test")
        assertEquals(mapOf("keep" to "1"), AppPushService.tags.toMap())
    }

    @Test
    fun tagsAsArray_leavesTheLocalTags() {
        AppPushService.tags["keep"] = "1"
        answers += PushApiService.Result.Success(response(true, JSONArray()), 200)
        PushSubscriptionService.register(context, "test")
        assertEquals(mapOf("keep" to "1"), AppPushService.tags.toMap())
    }

    @Test
    fun tagAddedWhileInFlight_isNotWipedByTheResponse() {
        answers += PushApiService.Result.Success(response(true, JSONObject().put("plan", "gold")), 200)
        whileInFlight = { PushUser.addTag("screen", "home") }

        PushSubscriptionService.register(context, "test")

        assertEquals("home", AppPushService.tags["screen"])
    }

    // MARK: - Registration retry

    @Test
    fun retryableFailure_retriesWithBackoff_thenStops() {
        answers += PushApiService.Result.Failure("offline", true)

        PushSubscriptionService.register(context, "test")
        assertEquals(1, registrations.size)

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(4_999))
        assertEquals(1, registrations.size)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
        assertEquals(2, registrations.size)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(15))
        assertEquals(3, registrations.size)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(45))
        assertEquals(4, registrations.size)
        // Three retries per process, then wait for the next launch.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(10))
        assertEquals(4, registrations.size)
    }

    @Test
    fun retryAfter_isHonoured() {
        answers += PushApiService.Result.Failure("HTTP 429", true, 429, retryAfterMs = 60_000)
        answers += PushApiService.Result.Success(response(true), 200)

        PushSubscriptionService.register(context, "test")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(59))
        assertEquals(1, registrations.size)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(2, registrations.size)
        assertTrue(IamController.config.isIAMEnabled)
    }

    @Test
    fun permanentFailure_doesNotRetry() {
        answers += PushApiService.Result.Failure("HTTP 400", false, 400)

        PushSubscriptionService.register(context, "test")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(5))

        assertEquals(1, registrations.size)
    }
}
