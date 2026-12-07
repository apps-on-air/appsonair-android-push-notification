package com.appsonair.apppush.iam

import android.content.Context
import android.util.AtomicFile
import com.appsonair.apppush.AppPushService
import com.appsonair.apppush.LogLevel
import org.json.JSONObject
import java.io.File

/**
 * Keeps the last [IamSubscriptionConfig] across launches, as one file written atomically, so the
 * flags, the domains and the user context always change together (§4.5).
 *
 * Lives in `noBackupFilesDir/appsonair_iam/`: the config belongs to this install and must not be
 * restored onto another device by Auto Backup. Tied to the app id, so a build pointed at another
 * app never reuses this one's domains.
 */
internal class IamConfigStore(context: Context, private val appId: String) {

    private val file = AtomicFile(File(dir(context), FILE_NAME))

    fun load(): IamSubscriptionConfig? {
        val json = runCatching { JSONObject(String(file.readFully(), Charsets.UTF_8)) }.getOrElse {
            if (it !is java.io.FileNotFoundException) {
                AppPushService.log("IAM: saved config unreadable — ignored.", LogLevel.WARN, it)
            }
            return null
        }
        if (json.optString(KEY_APP_ID) != appId) {
            AppPushService.log("IAM: saved config belongs to another app id — ignored.", LogLevel.WARN)
            return null
        }
        return SubscriptionConfigParser.fromSaved(json)
            ?: run { AppPushService.log("IAM: saved config damaged — ignored.", LogLevel.WARN); null }
    }

    /** Writes [config] whole, or leaves the previous file untouched. Returns whether it was written. */
    fun save(config: IamSubscriptionConfig): Boolean {
        val bytes = config.toJson().put(KEY_APP_ID, appId).toString().toByteArray(Charsets.UTF_8)
        val out = runCatching { file.startWrite() }.getOrElse {
            AppPushService.log("IAM: config not saved — ${it.message}", LogLevel.WARN)
            return false
        }
        return try {
            out.write(bytes)
            file.finishWrite(out)
            true
        } catch (e: Exception) {
            file.failWrite(out)
            AppPushService.log("IAM: config not saved — ${e.message}", LogLevel.WARN)
            false
        }
    }

    companion object {
        const val DIR_NAME = "appsonair_iam"
        private const val FILE_NAME = "config.json"
        private const val KEY_APP_ID = "appId"

        fun dir(context: Context): File = File(context.noBackupFilesDir, DIR_NAME).apply { mkdirs() }
    }
}
