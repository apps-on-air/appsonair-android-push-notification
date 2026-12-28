package com.appsonair.apppush.iam.action

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import com.appsonair.apppush.AppPushService
import com.appsonair.apppush.LogLevel

/**
 * Invisible Activity that asks for the permission behind `LOCATION_PROMPT` and `PUSH_PROMPT`
 * (P14), so the host Activity needs no `onRequestPermissionsResult` wiring. Location is
 * while-in-use only, never background; no location is ever read or sent (§8.9).
 *
 * Always asks Android first. "Asked before and no rationale" does not mean denied for good: it
 * is the same after the user only closed the dialog, or allowed approximate and precise is asked
 * now. Only when Android refuses without showing a dialog does the Settings page open instead.
 */
internal class IamPermissionActivity : Activity() {

    private lateinit var permissions: Array<String>
    /** Null after a recreate: the dialog was up, so the answer is the user's. */
    private var requestedAt: Long? = null

    private val isPush get() = android.Manifest.permission.POST_NOTIFICATIONS in permissions

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        permissions = intent.getStringArrayExtra(EXTRA_PERMISSIONS)?.takeIf { it.isNotEmpty() } ?: run { finishNow(); return }
        if (savedInstanceState != null) return // recreated mid-request: the result still comes here
        requestedAt = SystemClock.elapsedRealtime()
        requestPermissions(permissions, REQUEST_CODE)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (requestCode != REQUEST_CODE) return
        val tookMs = requestedAt?.let { SystemClock.elapsedRealtime() - it }
        val denied = permissions.filterIndexed { i, _ -> grantResults.getOrNull(i) == PackageManager.PERMISSION_DENIED }
        val noDialog = tookMs != null && tookMs < NO_DIALOG_MS
        AppPushService.log("IAM: permission answer after $tookMs ms, denied=$denied.", LogLevel.DEBUG)
        if (denied.isNotEmpty() && noDialog && denied.none { shouldShowRequestPermissionRationale(it) }) {
            AppPushService.log("IAM: permission denied for good — opening Settings.", LogLevel.INFO)
            openSettings(this, notifications = isPush)
        }
        // Approximate is enough: on Android 12+ the user may grant coarse when fine was asked.
        if (!isPush) onResult?.invoke(grantResults.any { it == PackageManager.PERMISSION_GRANTED })
        finishNow()
    }

    private fun finishNow() {
        finish()
        overridePendingTransition(0, 0)
    }

    companion object {
        private const val EXTRA_PERMISSIONS = "com.appsonair.apppush.iam.permissions"
        internal const val REQUEST_CODE = 4108
        /** A refusal faster than this came from Android, not from someone reading a dialog. */
        internal const val NO_DIALOG_MS = 500L

        /** Result of the last location prompt, for the facade's callback (A8). */
        @Volatile var onResult: ((granted: Boolean) -> Unit)? = null

        fun start(from: Context, permissions: Array<String>) {
            val intent = Intent(from, IamPermissionActivity::class.java)
                .putExtra(EXTRA_PERMISSIONS, permissions)
                .apply { if (from !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            from.startActivity(intent)
        }

        private fun openSettings(from: Activity, notifications: Boolean) {
            val intent = if (notifications) {
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, from.packageName)
            } else {
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", from.packageName, null))
            }
            try {
                from.startActivity(intent)
            } catch (e: ActivityNotFoundException) {
                AppPushService.log("IAM: no Settings screen to open.", LogLevel.WARN)
            }
        }
    }
}
