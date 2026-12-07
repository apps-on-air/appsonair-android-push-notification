package com.appsonair.apppush.iam

import java.io.IOException

/**
 * A scripted CDN for tests. Each host serves files by path; a host can be made to fail. Records
 * every request as "METHOD host/path".
 */
internal class FakeCdn : CdnTransport {

    class File(
        var body: String,
        var etag: String? = null,
        var lastModified: String? = null,
        /** Validators a HEAD returns, when they should differ from the GET's. */
        var headEtag: String? = null
    )

    /** host → path (after the host, e.g. "app-1/segment/segments.json") → file. */
    val hosts = mutableMapOf<String, MutableMap<String, File>>()
    /** host → method → status to answer instead of serving. */
    val statusOverride = mutableMapOf<String, MutableMap<String, Int>>()
    /** Hosts that throw IOException (offline, timeout, TLS). */
    val unreachable = mutableSetOf<String>()
    var dateHeader: String? = null
    val requests = mutableListOf<String>()

    fun put(host: String, path: String, file: File) {
        hosts.getOrPut(host) { mutableMapOf() }[path] = file
    }

    fun override(host: String, method: String, status: Int) {
        statusOverride.getOrPut(host) { mutableMapOf() }[method] = status
    }

    override fun execute(method: String, url: String, maxBodyBytes: Long): CdnResponse {
        val rest = url.removePrefix("https://")
        val host = rest.substringBefore('/')
        val path = rest.substringAfter('/')
        requests += "$method $host/$path"
        if (host in unreachable) throw IOException("unreachable $host")
        val headers = mutableMapOf<String, String>()
        dateHeader?.let { headers["date"] = it }
        statusOverride[host]?.get(method)?.let { return CdnResponse(it, headers, null) }
        val file = hosts[host]?.get(path) ?: return CdnResponse(404, headers, null)
        val etag = if (method == "HEAD") file.headEtag ?: file.etag else file.etag
        etag?.let { headers["etag"] = it }
        file.lastModified?.let { headers["last-modified"] = it }
        if (method == "HEAD") return CdnResponse(200, headers, null)
        val bytes = file.body.toByteArray()
        if (bytes.size > maxBodyBytes) throw CdnBodyTooLargeException(maxBodyBytes)
        return CdnResponse(200, headers, bytes)
    }
}
