package com.appsonair.apppush.utils

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings

/** Opens this app's notification settings. */
internal fun notificationSettingsIntent(context: Context): Intent =
    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        .apply {
            // Android 7 has the same screen but reads these extras, and closes at once without them.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                putExtra("app_package", context.packageName)
                putExtra("app_uid", context.applicationInfo.uid)
            }
        }
