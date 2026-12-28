package com.appsonair.apppush.iam

import java.util.Locale

/**
 * A CDN domain from the backend's `cdnDomains`: an https host, optionally followed by a path prefix the files sit
 * under (`appsonair-local.b-cdn.net/app-details`). Files are fetched from `https://{domain}/{appId}/{file}`.
 */
internal object CdnDomain {

    // RFC 1123 hostname: labels of letters, digits and inner hyphens, at least one dot, no trailing dot.
    // No scheme, port, userinfo or IP literal.
    private val HOSTNAME = Regex(
        "^(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z](?:[a-z0-9-]{0,61}[a-z0-9])?$"
    )

    // One path segment: URL-safe unreserved characters only, so no query, fragment, escape or `..`.
    private val SEGMENT = Regex("^[A-Za-z0-9._~-]{1,64}$")

    private const val MAX_SEGMENTS = 8

    /**
     * The domain in canonical form (host lower-cased, path case kept, no trailing slash), or null when it is not a
     * bare host with an optional safe path prefix.
     */
    fun normalize(raw: String?): String? {
        val value = raw?.trim()?.trimEnd('/') ?: return null
        if (value.isEmpty()) return null
        val slash = value.indexOf('/')
        val host = (if (slash < 0) value else value.substring(0, slash)).lowercase(Locale.ROOT)
        if (!HOSTNAME.matches(host)) return null
        if (slash < 0) return host
        val segments = value.substring(slash + 1).split('/')
        if (segments.size > MAX_SEGMENTS) return null
        if (segments.any { !SEGMENT.matches(it) || it == "." || it == ".." }) return null
        return host + "/" + segments.joinToString("/")
    }

    /** Valid domains in canonical form, deduped, order kept. */
    fun sanitize(domains: List<String>): List<String> = domains.mapNotNull { normalize(it) }.distinct()
}
