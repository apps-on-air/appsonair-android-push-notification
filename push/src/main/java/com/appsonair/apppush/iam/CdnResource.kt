package com.appsonair.apppush.iam

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * One of the two files the backend publishes per app on every CDN (M5):
 * `https://{cdnDomain}/{APP_ID}/{path}`. Each has its own saved copy and version.
 */
internal sealed class CdnResource(
    /** Path after the app id on the CDN. */
    val path: String,
    /** Base name of the saved body and metadata files. */
    val fileName: String,
    /** Larger downloads are rejected before parsing (M27). */
    val maxBytes: Long,
    /** Top-level array the file must carry. */
    private val listKey: String
) {
    /** Audience rules for every segment the app's messages reference (`segments.schema.json` v1). */
    object Segments : CdnResource("segment/segments.json", "segments", 512L * 1024, "segments")

    /** Every ACTIVE and SCHEDULED message for the app in [language] (`inapp.schema.json` v1). */
    data class Messages(val language: String) :
        CdnResource("inapp/$language.json", "inapp_$language", 4L * 1024 * 1024, "messages")

    /**
     * Schema check before a download may replace the saved copy (M27): a JSON object with a
     * supported `v` and the list key as an array (empty is fine: "nothing to show" is an empty
     * file, never a 404). Entries are checked one by one when read, so one bad message or
     * segment never hides the rest. Returns the problem, or null when valid.
     */
    fun validate(json: JSONObject): String? {
        val v = json.opt("v")
        if (v !is Int || v < 1) return "v is not a positive integer ($v)"
        if (v > SUPPORTED_VERSION) return "v $v is newer than this SDK supports ($SUPPORTED_VERSION)"
        if (json.opt(listKey) !is JSONArray) return "$listKey is not an array"
        return null
    }

    override fun toString(): String = path

    companion object {
        const val SUPPORTED_VERSION = 1

        private val LANGUAGE = Regex("^[a-z]{2,3}(-[a-z0-9]{2,8})*$")
        private const val LAST_RESORT_LANGUAGE = "en"

        /**
         * Messages files to try, in order, for [language] (Q25, assumption): the exact tag, then
         * its base language, then `en`. Tags are lower-cased with `-` separators ("pt_BR" reads
         * as "pt-br"); an unusable value goes straight to `en`.
         */
        fun languageCandidates(language: String?): List<String> {
            val tag = language?.trim()?.replace('_', '-')?.lowercase(Locale.ROOT)
                ?.takeIf { LANGUAGE.matches(it) }
            val base = tag?.substringBefore('-')
            return listOfNotNull(tag, base, LAST_RESORT_LANGUAGE).distinct()
        }
    }
}
