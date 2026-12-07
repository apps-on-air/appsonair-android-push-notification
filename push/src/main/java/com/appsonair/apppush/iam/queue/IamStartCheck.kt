package com.appsonair.apppush.iam.queue

import com.appsonair.apppush.AppPushService
import com.appsonair.apppush.LogLevel
import com.appsonair.apppush.iam.CdnResource
import com.appsonair.apppush.iam.CdnTransport
import com.appsonair.apppush.iam.IamSnapshot
import java.util.concurrent.Executor

/**
 * The one HEAD on the messages file when a scheduled message's `start_at` timer fires (M20): a
 * message cancelled after our last download must not show. Same version as the saved copy →
 * show; a newer version → download it first and decide on that; the check failed → show anyway
 * (the saved copy was valid when it was checked).
 */
internal class IamStartCheck(
    private val transport: CdnTransport,
    private val appId: String,
    private val io: Executor
) {
    enum class Decision { SHOW, REFRESH }

    /** [done] runs on the IO thread; the caller applies its own 2 s timeout. */
    fun run(snapshot: IamSnapshot, done: (Decision) -> Unit) {
        val saved = snapshot.messages
        val language = snapshot.messagesLanguage
        if (saved == null || language == null) return done(Decision.SHOW)
        val url = "https://${saved.meta.domain}/$appId/${CdnResource.Messages(language).path}"
        io.execute {
            val decision = try {
                val response = transport.execute("HEAD", url, 0)
                if (response.code != 200) {
                    Decision.SHOW
                } else {
                    val etag = response.headers["etag"]
                    val lastModified = response.headers["last-modified"]
                    val same = when {
                        etag != null && saved.meta.etag != null -> etag == saved.meta.etag
                        lastModified != null && saved.meta.lastModified != null -> lastModified == saved.meta.lastModified
                        else -> true // nothing to compare: trust the saved copy
                    }
                    if (same) Decision.SHOW else Decision.REFRESH
                }
            } catch (t: Throwable) {
                AppPushService.log("IAM: start-time check failed — showing from the saved file. ${t.message}", LogLevel.DEBUG)
                Decision.SHOW
            }
            done(decision)
        }
    }
}
