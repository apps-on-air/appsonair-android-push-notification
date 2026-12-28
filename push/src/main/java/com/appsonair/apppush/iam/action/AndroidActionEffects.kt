package com.appsonair.apppush.iam.action

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.appsonair.apppush.AppPushService
import com.appsonair.apppush.LogLevel
import com.appsonair.apppush.PushInternalHooks
import com.appsonair.apppush.PushInternalListener
import com.appsonair.apppush.PushNotifications
import com.appsonair.apppush.iam.model.IamLocationPrecision

/**
 * The real side effects of a tap (§4.3, §8.9). Prompts wait until the dismiss has started and
 * run on the Activity in front, so the system dialog is never under the message.
 */
internal class AndroidActionEffects(
    private val appContext: Context,
    private val resumedActivity: () -> Activity? = { AppPushService.resumedActivity },
    /** The app's URL handler (A8); null = none set. */
    private val urlHandler: (IamClickResult) -> Boolean = { false }
) : IamActionEffects {

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun handleUrl(result: IamClickResult): Boolean =
        runCatching { urlHandler(result) }.getOrElse {
            AppPushService.log("IAM: URL handler threw — opening the URL ourselves.", LogLevel.ERROR, it)
            false
        }

    override fun openInBrowser(uri: Uri): Boolean {
        val intent = Intent(Intent.ACTION_VIEW, uri)
        if (uri.scheme.equals("http", true) || uri.scheme.equals("https", true)) intent.addCategory(Intent.CATEGORY_BROWSABLE)
        return start(intent)
    }

    override fun openInCustomTab(uri: Uri): Boolean {
        if (!CustomTabs.isAvailable) return false
        val activity = resumedActivity() ?: return false
        return runCatching { CustomTabs.launch(activity, uri); true }.getOrElse {
            AppPushService.log("IAM: Custom Tab failed — ${it.message}", LogLevel.WARN)
            false
        }
    }

    override fun openInHostApp(uri: Uri): Boolean =
        start(Intent(Intent.ACTION_VIEW, uri).setPackage(appContext.packageName))

    override fun requestPushPermission() = whenResumed { activity ->
        if (PushNotifications.permission(activity)) return@whenResumed
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            // Asks, or opens Settings when denied for good.
            AppPushService.notePermissionRequested()
            IamPermissionActivity.start(activity, arrayOf(Manifest.permission.POST_NOTIFICATIONS))
        } else {
            // No dialog exists: Android 12 and below, or notifications switched off in Settings.
            PushNotifications.requestPermission(activity, fallbackToSettings = true)
        }
    }

    override fun requestLocationPermission(precision: IamLocationPrecision): Boolean {
        val wanted = buildList {
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            // Android 12+ needs fine and coarse asked together; the user can still pick approximate.
            if (precision == IamLocationPrecision.PRECISE) add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val declared = declaredPermissions()
        if (!declared.containsAll(wanted)) {
            AppPushService.log(
                "IAM: LOCATION_PROMPT needs ${wanted.joinToString()} in the app's AndroidManifest — not shown.",
                LogLevel.WARN
            )
            return false
        }
        val granted = wanted.all { ContextCompat.checkSelfPermission(appContext, it) == PackageManager.PERMISSION_GRANTED }
        if (granted) return true
        whenResumed { activity -> IamPermissionActivity.start(activity, wanted.toTypedArray()) }
        return true
    }

    private fun declaredPermissions(): Set<String> = runCatching {
        @Suppress("DEPRECATION")
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appContext.packageManager.getPackageInfo(appContext.packageName, PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()))
        } else {
            appContext.packageManager.getPackageInfo(appContext.packageName, PackageManager.GET_PERMISSIONS)
        }
        info.requestedPermissions?.toSet().orEmpty()
    }.getOrDefault(emptySet())

    private fun start(intent: Intent): Boolean {
        val activity = resumedActivity()
        val context: Context = activity ?: appContext.also { intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        return try {
            context.startActivity(intent)
            true
        } catch (e: ActivityNotFoundException) {
            false
        } catch (e: SecurityException) {
            AppPushService.log("IAM: not allowed to open ${intent.data?.scheme} link — ${e.message}", LogLevel.WARN)
            false
        }
    }

    /**
     * Runs [block] after the current frame (the dismiss has started by then) on the resumed
     * Activity, or on the next one to resume.
     */
    private fun whenResumed(block: (Activity) -> Unit) {
        mainHandler.post {
            resumedActivity()?.let { block(it); return@post }
            PushInternalHooks.add(object : PushInternalListener {
                override fun onActivityResumed(activity: Activity) {
                    PushInternalHooks.remove(this)
                    block(activity)
                }
            })
        }
    }
}

/**
 * Custom Tabs without a hard dependency: androidx.browser is compileOnly, so this class is only
 * touched after [isAvailable] confirmed the host app ships it.
 */
private object CustomTabs {
    val isAvailable: Boolean by lazy {
        runCatching { Class.forName("androidx.browser.customtabs.CustomTabsIntent") }.isSuccess
    }

    fun launch(activity: Activity, uri: Uri) =
        androidx.browser.customtabs.CustomTabsIntent.Builder().build().launchUrl(activity, uri)
}
