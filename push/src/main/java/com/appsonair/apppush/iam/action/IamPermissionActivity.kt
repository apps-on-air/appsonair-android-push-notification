package com.appsonair.apppush.iam.action

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import com.appsonair.apppush.AppPushService
import com.appsonair.apppush.LogLevel

/**
 * Invisible Activity that asks for the location permission for `LOCATION_PROMPT` (P14), so the
 * host Activity needs no `onRequestPermissionsResult` wiring. While-in-use only, never background.
 *
 * Permanently denied (asked before and Android no longer offers the dialog): opens the app's
 * Settings page instead. No location is ever read or sent (§8.9).
 */
internal class IamPermissionActivity : Activity() {

    private lateinit var permissions: Array<String>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        permissions = intent.getStringArrayExtra(EXTRA_PERMISSIONS)?.takeIf { it.isNotEmpty() } ?: run { finishWith(false); return }
        if (savedInstanceState != null) return // recreated mid-request: the result still comes here

        val asked = AppPushService.storage.getBoolean(KEY_ASKED, false)
        val dialogOffered = permissions.any { shouldShowRequestPermissionRationale(it) }
        if (asked && !dialogOffered) {
            AppPushService.log("IAM: location permission denied for good — opening app Settings.", LogLevel.INFO)
            openAppSettings(this)
            finishWith(false)
            return
        }
        AppPushService.storage.putBoolean(KEY_ASKED, true)
        requestPermissions(permissions, REQUEST_CODE)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (requestCode != REQUEST_CODE) return
        // Approximate is enough: on Android 12+ the user may grant coarse when fine was asked.
        finishWith(grantResults.isNotEmpty() && grantResults.any { it == PackageManager.PERMISSION_GRANTED })
    }

    private fun finishWith(granted: Boolean) {
        onResult?.invoke(granted)
        finish()
        overridePendingTransition(0, 0)
    }

    companion object {
        private const val EXTRA_PERMISSIONS = "com.appsonair.apppush.iam.permissions"
        private const val REQUEST_CODE = 4108
        private const val KEY_ASKED = "iam_location_permission_asked"

        /** Result of the last prompt, for the facade's location-permission callback (A8). */
        @Volatile var onResult: ((granted: Boolean) -> Unit)? = null

        fun start(from: Context, permissions: Array<String>) {
            val intent = Intent(from, IamPermissionActivity::class.java)
                .putExtra(EXTRA_PERMISSIONS, permissions)
                .apply { if (from !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            from.startActivity(intent)
        }

        fun openAppSettings(from: Context) {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", from.packageName, null))
                .apply { if (from !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            try {
                from.startActivity(intent)
            } catch (e: ActivityNotFoundException) {
                AppPushService.log("IAM: no Settings screen to open.", LogLevel.WARN)
            }
        }
    }
}
