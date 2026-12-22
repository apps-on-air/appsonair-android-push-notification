package com.appsonair.apppush

import android.app.usage.StorageStatsManager
import android.content.Context
import android.os.Looper
import android.os.Process
import android.os.storage.StorageManager
import androidx.test.core.app.ApplicationProvider
import com.appsonair.apppush.services.PushApiService
import com.appsonair.apppush.services.PushSubscriptionService
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.StorageVolumeBuilder
import java.util.UUID

/**
 * GET subscriptions/{id}/opted-in answers `optedIn` (camelCase, no envelope). The SDK read
 * `opted_in`, never found it, and always returned the local value.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class OptedInResponseTest {

    private companion object {
        val VOLUME_UUID: UUID = UUID.fromString("00000000-0000-0000-0000-0000000000a5")
        const val SUBSCRIPTION_ID = "sub-opted-1"
    }

    private lateinit var context: Context

    /** What GET opted-in answers with; every other request succeeds with an empty body. */
    private var optedInResponse = JSONObject()
    private val gets = mutableListOf<String>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()

        // initialize() builds Core's DeviceInfoService, which reads storage figures that
        // Robolectric only answers once given data.
        val storageManager = context.getSystemService(Context.STORAGE_SERVICE) as StorageManager
        shadowOf(storageManager).addStorageVolume(
            StorageVolumeBuilder(
                "primary",
                context.filesDir,
                "Internal storage",
                Process.myUserHandle(),
                "mounted"
            ).setIsPrimary(true).setFsUuid(VOLUME_UUID.toString()).build()
        )
        val storageStats =
            context.getSystemService(Context.STORAGE_STATS_SERVICE) as StorageStatsManager
        listOf(VOLUME_UUID, StorageManager.UUID_DEFAULT).forEach {
            shadowOf(storageStats)
                .setStorageDeviceFreeAndTotalBytes(it, 512L * 1024 * 1024, 1024L * 1024 * 1024)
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

        PushApiService.transport = { method, path, _, onResult ->
            if (method == "GET" && path == "subscriptions/$SUBSCRIPTION_ID/opted-in") {
                gets += path
                onResult(PushApiService.Result.Success(optedInResponse))
            } else {
                onResult(PushApiService.Result.Success(JSONObject()))
            }
        }

        AppPushService.initialize(context)
        shadowOf(Looper.getMainLooper()).idle()
        AppPushService.subscriptionId = SUBSCRIPTION_ID
        gets.clear()
    }

    @After
    fun tearDown() {
        PushApiService.transport = null
        AppPushService.isOptedOut = false
        AppPushService.storage.prefs.edit().clear().commit()
    }

    private fun fetch(): Boolean? {
        var fetched: Boolean? = null
        PushSubscriptionService.fetchOptedIn { fetched = it }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, gets.size)
        return fetched
    }

    @Test
    fun camelCaseOptedIn_isRead() {
        AppPushService.isOptedOut = false // local says opted in
        optedInResponse = JSONObject()
            .put("optedIn", false).put("enabled", true).put("status", "active")

        assertEquals(false, fetch())
        assertEquals(true, AppPushService.isOptedOut)
    }

    @Test
    fun camelCaseOptedIn_winsOverSnakeCase() {
        AppPushService.isOptedOut = true
        optedInResponse = JSONObject().put("optedIn", true).put("opted_in", false)

        assertEquals(true, fetch())
    }

    @Test
    fun snakeCaseOptedIn_isTheFallback() {
        AppPushService.isOptedOut = true // local says opted out
        optedInResponse = JSONObject().put("opted_in", true)

        assertEquals(true, fetch())
        assertEquals(false, AppPushService.isOptedOut)
    }

    @Test
    fun neitherKey_returnsLocalValue() {
        AppPushService.isOptedOut = true
        optedInResponse = JSONObject().put("enabled", true).put("status", "active")

        assertEquals(false, fetch())
        assertEquals(true, AppPushService.isOptedOut)
    }
}
