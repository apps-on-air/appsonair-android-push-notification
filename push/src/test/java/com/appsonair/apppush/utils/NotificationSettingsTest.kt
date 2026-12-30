package com.appsonair.apppush.utils

import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import com.appsonair.apppush.PushNotifications
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The settings screen must be told which app it is for, in the way each Android version reads it. */
@RunWith(RobolectricTestRunner::class)
class NotificationSettingsTest {

    private val activity = Robolectric.buildActivity(Activity::class.java).create().get()

    private fun openedByRequestPermission(): Intent {
        shadowOf(activity.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).setNotificationsEnabled(false)
        PushNotifications.requestPermission(activity, fallbackToSettings = true)
        return shadowOf(activity).nextStartedActivity
    }

    @Test
    @Config(sdk = [24, 25])
    fun android7_getsThePackageAndUidItReads() {
        val intent = openedByRequestPermission()
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, intent.action)
        assertEquals(activity.packageName, intent.getStringExtra("app_package"))
        assertEquals(activity.applicationInfo.uid, intent.getIntExtra("app_uid", -1))
    }

    @Test
    @Config(sdk = [26, 33])
    fun android8AndNewer_getThePublicExtraOnly() {
        val intent = openedByRequestPermission()
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, intent.action)
        assertEquals(activity.packageName, intent.getStringExtra(Settings.EXTRA_APP_PACKAGE))
        assertFalse(intent.hasExtra("app_package"))
    }
}
