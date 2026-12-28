package com.appsonair.apppush.iam.action

import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.Manifest.permission.POST_NOTIFICATIONS
import android.content.Intent
import android.content.pm.PackageManager.PERMISSION_DENIED
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.os.Looper
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/** Android refusing by itself opens Settings; a person closing or denying the dialog does not. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class IamPermissionActivityTest {

    private val results = mutableListOf<Boolean>()

    @After
    fun tearDown() { IamPermissionActivity.onResult = null }

    private fun answer(afterMs: Long, vararg answers: Pair<String, Int>, rationale: Boolean = false): Intent? {
        IamPermissionActivity.onResult = { results += it }
        val names = answers.map { it.first }.toTypedArray()
        val intent = Intent(ApplicationProvider.getApplicationContext(), IamPermissionActivity::class.java)
            .putExtra("com.appsonair.apppush.iam.permissions", names)
        val activity = Robolectric.buildActivity(IamPermissionActivity::class.java, intent).create().get()
        assertEquals(names.toList(), shadowOf(activity).lastRequestedPermission.requestedPermissions.toList())
        shadowOf(activity).nextStartedActivity // Android's own request
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(afterMs))
        names.forEach { shadowOf(activity.packageManager).setShouldShowRequestPermissionRationale(it, rationale) }
        activity.onRequestPermissionsResult(IamPermissionActivity.REQUEST_CODE, names, answers.map { it.second }.toIntArray())
        assertTrue(activity.isFinishing)
        return shadowOf(activity).nextStartedActivity
    }

    @Test
    fun refusedWithoutADialog_opensAppSettings() {
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, answer(80, ACCESS_COARSE_LOCATION to PERMISSION_DENIED)?.action)
        assertEquals(listOf(false), results)
    }

    @Test
    fun dialogClosedOrDenied_staysInTheApp() {
        assertNull(answer(2_000, ACCESS_COARSE_LOCATION to PERMISSION_DENIED))
        assertNull(answer(100, ACCESS_COARSE_LOCATION to PERMISSION_DENIED, rationale = true))
        assertEquals(listOf(false, false), results)
    }

    @Test
    fun preciseAsked_approximateKept_countsAsGranted() {
        assertNull(answer(2_000, ACCESS_COARSE_LOCATION to PERMISSION_GRANTED, ACCESS_FINE_LOCATION to PERMISSION_DENIED))
        assertEquals(listOf(true), results)
    }

    @Test
    fun pushRefusedWithoutADialog_opensNotificationSettings_andIsNotALocationResult() {
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, answer(80, POST_NOTIFICATIONS to PERMISSION_DENIED)?.action)
        assertNull(answer(2_000, POST_NOTIFICATIONS to PERMISSION_DENIED))
        assertTrue(results.isEmpty())
    }
}
