package com.appsonair.apppush.iam

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

/** One CDN answer. Header names lower-cased. [body] is null for HEAD. */
internal class CdnResponse(val code: Int, val headers: Map<String, String>, val body: ByteArray?)

/** The body was larger than the resource allows; nothing of it is used. */
internal class CdnBodyTooLargeException(limit: Long) : IOException("body larger than $limit bytes")

/**
 * HEAD and GET against a CDN, with response headers and the raw body (P16). Separate from
 * PushApiService, which has no HEAD, hides headers and turns invalid JSON into `{}`. A fake
 * implementation is the test seam.
 */
internal fun interface CdnTransport {
    /** Throws IOException for anything short of an HTTP answer (offline, timeout, TLS, too large). */
    @Throws(IOException::class)
    fun execute(method: String, url: String, maxBodyBytes: Long): CdnResponse
}

internal class OkHttpCdnTransport(base: OkHttpClient) : CdnTransport {

    // Shares the push client's connection pool and dispatcher, with CDN timeouts (§8.4).
    private val client = base.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()

    override fun execute(method: String, url: String, maxBodyBytes: Long): CdnResponse {
        val request = Request.Builder()
            .url(url)
            .method(method, null)
            .header("Accept", "application/json")
            .build()
        client.newCall(request).execute().use { response ->
            val headers = response.headers.toMultimap()
                .mapKeys { (name, _) -> name.lowercase() }
                .mapValues { (_, values) -> values.joinToString(",") }
            if (method == "HEAD" || response.code != 200) return CdnResponse(response.code, headers, null)

            val body = response.body ?: return CdnResponse(response.code, headers, ByteArray(0))
            if (body.contentLength() > maxBodyBytes) throw CdnBodyTooLargeException(maxBodyBytes)
            // Read at most one byte past the limit, so a lying or missing Content-Length cannot
            // make us buffer an unbounded body.
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            body.byteStream().use { input ->
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    if (out.size() > maxBodyBytes) throw CdnBodyTooLargeException(maxBodyBytes)
                }
            }
            return CdnResponse(response.code, headers, out.toByteArray())
        }
    }
}
