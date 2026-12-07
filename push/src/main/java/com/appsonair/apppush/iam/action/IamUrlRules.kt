package com.appsonair.apppush.iam.action

import android.net.Uri
import com.appsonair.apppush.iam.model.IamActionType
import java.util.Locale

/**
 * URL rules for `OPEN_URL` and `DEEP_LINK` (§4.3, SDK scope §12), checked again on the device
 * even though the console and backend check on write.
 */
internal object IamUrlRules {

    const val MAX_LENGTH = 2048

    private val BLOCKED = setOf("javascript", "data", "file", "content", "intent", "about", "blob", "vbscript", "android-app")
    private val OPEN_URL_SCHEMES = setOf("https", "http", "mailto", "tel")
    private val SCHEME = Regex("^[a-z][a-z0-9+.-]*$")

    sealed class Check {
        class Allowed(val uri: Uri) : Check()
        class Rejected(val reason: String) : Check()
    }

    fun check(type: IamActionType, url: String?): Check {
        val raw = url?.trim() ?: return Check.Rejected("no url")
        if (raw.isEmpty()) return Check.Rejected("no url")
        if (raw.length > MAX_LENGTH) return Check.Rejected("url longer than $MAX_LENGTH")
        if (raw.any { it.isISOControl() || it == ' ' }) return Check.Rejected("url has spaces or control characters")
        val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return Check.Rejected("url does not parse")
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme == null || !SCHEME.matches(scheme)) return Check.Rejected("url has no valid scheme")
        if (scheme in BLOCKED) return Check.Rejected("scheme \"$scheme\" is blocked")
        when (type) {
            IamActionType.OPEN_URL -> {
                if (scheme !in OPEN_URL_SCHEMES) return Check.Rejected("scheme \"$scheme\" not allowed for OPEN_URL")
                if ((scheme == "http" || scheme == "https") && uri.host.isNullOrBlank()) return Check.Rejected("url has no host")
            }
            IamActionType.DEEP_LINK -> if ((scheme == "http" || scheme == "https") && uri.host.isNullOrBlank()) {
                return Check.Rejected("url has no host")
            }
            else -> return Check.Rejected("$type takes no url")
        }
        return Check.Allowed(uri)
    }
}
