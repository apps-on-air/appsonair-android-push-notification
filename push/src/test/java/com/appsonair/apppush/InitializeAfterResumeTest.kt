package com.appsonair.apppush

import android.app.usage.StorageStatsManager
import android.content.Context
import android.os.Looper
import android.os.Process
import android.os.storage.StorageManager
import androidx.activity.ComponentActivity
import androidx.test.core.app.ApplicationProvider
import com.appsonair.apppush.services.PushApiService
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.StorageVolumeBuilder
import java.util.UUID

/**
 * Wrappers (React Native, Flutter) call initialize() after their Activity resumed, so the SDK's
 * lifecycle callbacks never see that resume. Found on a device: an in-app message from the React
 * Native example waited for "an Activity in front" forever.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class InitializeAfterResumeTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        // initialize() builds Core's DeviceInfoService, which reads storage figures (see
        // NotificationPermissionChangeTest for why these shadows are needed).
        val volume = UUID.fromString("00000000-0000-0000-0000-0000000000a2")
        val storageManager = context.getSystemService(Context.STORAGE_SERVICE) as StorageManager
        shadowOf(storageManager).addStorageVolume(
            StorageVolumeBuilder("primary", context.filesDir, "Internal storage", Process.myUserHandle(), "mounted")
                .setIsPrimary(true).setFsUuid(volume.toString()).build()
        )
        val storageStats = context.getSystemService(Context.STORAGE_STATS_SERVICE) as StorageStatsManager
        listOf(volume, StorageManager.UUID_DEFAULT).forEach {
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
        PushApiService.transport = { _, _, _, onResult -> onResult(PushApiService.Result.Success(JSONObject())) }
    }

    @After
    fun tearDown() {
        PushApiService.transport = null
    }

    @Test
    fun initializeWithAResumedActivity_makesItTheOneInFront() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()

        AppPushService.initialize(activity)
        shadowOf(Looper.getMainLooper()).idle()

        assertSame(activity, AppPushService.resumedActivity)
    }

    @Test
    fun initializeWithAnActivityNotYetResumed_waitsForItsResume() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).create().start()

        AppPushService.initialize(controller.get())
        shadowOf(Looper.getMainLooper()).idle()
        assertNotSame(controller.get(), AppPushService.resumedActivity)

        controller.resume()
        assertSame(controller.get(), AppPushService.resumedActivity)
    }
}
