package com.appsonair.apppush

import android.app.usage.StorageStatsManager
import android.content.Context
import android.os.Looper
import android.os.Process
import android.os.storage.StorageManager
import androidx.test.core.app.ApplicationProvider
import com.appsonair.apppush.services.PushApiService
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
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
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * An event recorded offline and flushed hours later was counted at flush time: the body carried
 * no time of its own. It now sends the event's `timestamp` in epoch seconds, plus `device_id`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class EventTimestampTest {

    private companion object {
        val VOLUME_UUID: UUID = UUID.fromString("00000000-0000-0000-0000-0000000000a6")
        const val SUBSCRIPTION_ID = "sub-events-1"
        const val EVENT_TIME_MS = 1_700_000_123_456L
        const val EVENT_TIME_S = 1_700_000_123L
    }

    private lateinit var context: Context

    /** Every events/ request: path to body. Written from the flush thread. */
    private val events = Collections.synchronizedList(mutableListOf<Pair<String, JSONObject>>())
    private var sent = CountDownLatch(0)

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

        PushApiService.transport = { _, path, body, onResult ->
            if (path.startsWith("events/")) {
                events += path to (body as JSONObject)
                onResult(PushApiService.Result.Success(JSONObject()))
                sent.countDown()
            } else {
                onResult(PushApiService.Result.Success(JSONObject()))
            }
        }

        AppPushService.initialize(context)
        shadowOf(Looper.getMainLooper()).idle()
        AppPushService.storage.prefs.edit().clear().commit()
        AppPushService.subscriptionId = SUBSCRIPTION_ID
        events.clear()
    }

    @After
    fun tearDown() {
        PushApiService.transport = null
        AppPushService.storage.prefs.edit().clear().commit()
    }

    private fun flush(vararg queued: PushEvent): List<Pair<String, JSONObject>> {
        sent = CountDownLatch(queued.size)
        queued.forEach { PushEventQueue.enqueue(it) }
        PushEventQueue.flush()
        assertTrue("events not sent: $events", sent.await(5, TimeUnit.SECONDS))
        return events.toList()
    }

    private fun event(type: PushEventType, deviceId: String = "device-1") = PushEvent(
        type = type,
        notificationId = "notif-1",
        subscriptionId = SUBSCRIPTION_ID,
        actionId = if (type == PushEventType.CLICKED) "track" else null,
        sendId = "send-1",
        timestamp = EVENT_TIME_MS,
        deviceId = deviceId
    )

    @Test
    fun everyEventType_sendsItsOwnTimeInEpochSeconds() {
        val sentEvents = flush(
            event(PushEventType.OPENED),
            event(PushEventType.CLICKED),
            event(PushEventType.DELIVERED)
        )

        assertEquals(
            listOf("events/opened", "events/clicked", "events/delivered"),
            sentEvents.map { it.first }
        )
        sentEvents.forEach { (path, body) ->
            assertEquals("$path timestamp", EVENT_TIME_S, body.getLong("timestamp"))
            assertEquals("$path device_id", "device-1", body.getString("device_id"))
        }
    }

    @Test
    fun blankDeviceId_isOmitted() {
        val (_, body) = flush(event(PushEventType.OPENED, deviceId = "")).single()

        assertFalse("device_id should be omitted: $body", body.has("device_id"))
        assertEquals(EVENT_TIME_S, body.getLong("timestamp"))
    }
}
