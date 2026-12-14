package com.appsonair.apppush.iam

import com.appsonair.apppush.AppPushService
import com.appsonair.apppush.LogLevel
import org.json.JSONObject
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Locale
import java.util.TimeZone

/** How one refresh of one file ended. */
internal sealed class FetchOutcome {
    /** A new, valid body was downloaded (and saved, unless the disk write failed). */
    class Updated(val file: CachedCdnFile) : FetchOutcome()

    /** The saved copy is current; [meta] carries the new check time. */
    class Unchanged(val meta: CdnFileMeta) : FetchOutcome()

    /** No CDN gave a valid answer; the saved copy is kept. [allNotFound]: every CDN tried said 404. */
    class Failed(val reason: String, val allNotFound: Boolean) : FetchOutcome()
}

/**
 * Refreshes one CDN file: HEAD first, GET on the same CDN only when the version changed,
 * CDNs tried strictly in the given order, stopping at the first valid answer (§8.4).
 *
 * Synchronous and blocking: run it off the main thread and off `aoa-iam`. Never lets a bad
 * download replace a good copy (M27).
 */
internal class CdnResourceFetcher(
    private val transport: CdnTransport,
    private val store: IamFileStore,
    private val appId: String,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    /** Hosts that answered HEAD with 405: GET only for the rest of the process. */
    private val noHeadDomains: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())

    /** Server time minus device time, from the last CDN `Date` header; null until one is seen. */
    @Volatile var clockOffsetMs: Long? = null
        private set

    private sealed class Attempt {
        class Done(val outcome: FetchOutcome) : Attempt()
        object NotFound : Attempt()
        class Failed(val reason: String) : Attempt()
    }

    fun fetch(resource: CdnResource, domains: List<String>): FetchOutcome {
        val cached = store.load(resource)
        val deadline = clock() + BUDGET_MS
        var tried = 0
        var notFound = 0
        val reasons = mutableListOf<String>()

        for (domain in sanitize(domains)) {
            if (tried > 0 && clock() >= deadline) {
                reasons += "time budget used up"
                break
            }
            tried++
            when (val attempt = tryDomain(resource, domain, cached)) {
                is Attempt.Done -> return attempt.outcome
                Attempt.NotFound -> { notFound++; reasons += "$domain: 404" }
                is Attempt.Failed -> reasons += "$domain: ${attempt.reason}"
            }
        }
        if (tried == 0) reasons += "no usable CDN domain"
        val reason = reasons.joinToString("; ")
        AppPushService.log("IAM: $resource refresh failed on every CDN — $reason. Saved copy kept.", LogLevel.WARN)
        return FetchOutcome.Failed(reason, allNotFound = tried > 0 && notFound == tried)
    }

    private fun tryDomain(resource: CdnResource, domain: String, cached: CachedCdnFile?): Attempt {
        val url = "https://$domain/$appId/${resource.path}"

        if (domain !in noHeadDomains) {
            val head = try {
                transport.execute("HEAD", url, 0)
            } catch (e: IOException) {
                return Attempt.Failed("HEAD ${e.javaClass.simpleName}: ${e.message}")
            }
            recordDate(head)
            when (head.code) {
                200 -> if (cached != null && sameVersion(head, cached.meta, domain)) {
                    val meta = cached.meta.copy(fetchedAtMs = clock())
                    store.saveMeta(resource, meta)
                    AppPushService.log("IAM: $resource unchanged on $domain (HEAD).", LogLevel.DEBUG)
                    return Attempt.Done(FetchOutcome.Unchanged(meta))
                }
                405 -> {
                    noHeadDomains += domain
                    AppPushService.log("IAM: $domain refuses HEAD — using GET there from now on.", LogLevel.DEBUG)
                }
                404 -> return Attempt.NotFound
                else -> return Attempt.Failed("HEAD ${head.code}")
            }
        }

        val get = try {
            transport.execute("GET", url, resource.maxBytes)
        } catch (e: IOException) {
            return Attempt.Failed("GET ${e.javaClass.simpleName}: ${e.message}")
        }
        recordDate(get)
        if (get.code == 404) return Attempt.NotFound
        if (get.code != 200) return Attempt.Failed("GET ${get.code}")
        val body = get.body ?: return Attempt.Failed("GET returned no body")
        if (body.size > resource.maxBytes) return Attempt.Failed("body larger than ${resource.maxBytes} bytes")

        val json = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull()
            ?: return Attempt.Failed("body is not a JSON object")
        resource.validate(json)?.let { return Attempt.Failed("invalid body: $it") }

        // The version saved is always the GET's: an edge can change between HEAD and GET.
        val meta = CdnFileMeta(
            domain = domain,
            etag = get.headers[ETAG]?.takeIf { it.isNotBlank() },
            lastModified = get.headers[LAST_MODIFIED]?.takeIf { it.isNotBlank() },
            sha256 = IamFileStore.sha256Hex(body),
            fetchedAtMs = clock(),
            appId = appId
        )
        if (cached != null && cached.meta.sha256 == meta.sha256) {
            store.saveMeta(resource, meta)
            AppPushService.log("IAM: $resource unchanged on $domain (same content).", LogLevel.DEBUG)
            return Attempt.Done(FetchOutcome.Unchanged(meta))
        }
        if (!store.save(resource, body, meta)) {
            AppPushService.log("IAM: $resource downloaded but not saved — used for this run only.", LogLevel.WARN)
        }
        AppPushService.log("IAM: $resource updated from $domain (${body.size} bytes).", LogLevel.INFO)
        return Attempt.Done(FetchOutcome.Updated(CachedCdnFile(body, json, meta)))
    }

    /**
     * The HEAD's validators match what was saved from this same host. ETags are not portable
     * between CDN hosts. With an ETag on both sides it decides; otherwise Last-Modified does.
     * No validators at all is never a match: the GET then compares sha256.
     */
    private fun sameVersion(head: CdnResponse, meta: CdnFileMeta, domain: String): Boolean {
        if (meta.domain != domain) return false
        val etag = head.headers[ETAG]?.takeIf { it.isNotBlank() }
        if (etag != null && meta.etag != null) return etag == meta.etag
        val lastModified = head.headers[LAST_MODIFIED]?.takeIf { it.isNotBlank() }
        if (lastModified != null && meta.lastModified != null) return lastModified == meta.lastModified
        return false
    }

    private fun recordDate(response: CdnResponse) {
        val date = response.headers["date"] ?: return
        val serverMs = runCatching { httpDate().parse(date)?.time }.getOrNull() ?: return
        clockOffsetMs = serverMs - clock()
    }

    companion object {
        /** About 20 s per file across all CDNs (§8.4). */
        const val BUDGET_MS = 20_000L
        private const val ETAG = "etag"
        private const val LAST_MODIFIED = "last-modified"

        private val HOSTNAME = Regex(
            "^(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z](?:[a-z0-9-]{0,61}[a-z0-9])?$"
        )

        /** Dedupe, lower-case, valid hostnames only; order kept. */
        fun sanitize(domains: List<String>): List<String> =
            domains.map { it.trim().lowercase(Locale.ROOT) }.filter { HOSTNAME.matches(it) }.distinct()

        private fun httpDate() = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("GMT") }
    }
}
