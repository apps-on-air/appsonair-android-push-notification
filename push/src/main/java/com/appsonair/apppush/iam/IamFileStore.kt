package com.appsonair.apppush.iam

import android.util.AtomicFile
import com.appsonair.apppush.AppPushService
import com.appsonair.apppush.LogLevel
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest

/** What we know about a saved CDN file (§8.4, "Files"). */
internal data class CdnFileMeta(
    /** CDN host the body came from. Its validators count only against that same host. */
    val domain: String,
    /** Validators from the GET that produced the body, never from a HEAD (M24). */
    val etag: String?,
    val lastModified: String?,
    /** Hex sha256 of the body, checked on load. */
    val sha256: String,
    /** Last successful check (HEAD match or valid GET), epoch ms. Drives the 72 h limit (M27). */
    val fetchedAtMs: Long,
    /** App the file was fetched for; null in files saved before it was recorded. */
    val appId: String? = null
) {
    fun toJson(): JSONObject = JSONObject()
        .put("domain", domain)
        .put("etag", etag ?: JSONObject.NULL)
        .put("lastModified", lastModified ?: JSONObject.NULL)
        .put("sha256", sha256)
        .put("fetchedAt", fetchedAtMs)
        .put("appId", appId ?: JSONObject.NULL)

    companion object {
        fun fromJson(json: JSONObject): CdnFileMeta? = runCatching {
            CdnFileMeta(
                domain = json.getString("domain"),
                etag = json.optString("etag").takeUnless { json.isNull("etag") || it.isEmpty() },
                lastModified = json.optString("lastModified").takeUnless { json.isNull("lastModified") || it.isEmpty() },
                sha256 = json.getString("sha256"),
                fetchedAtMs = json.getLong("fetchedAt"),
                appId = json.optString("appId").takeUnless { json.isNull("appId") || it.isEmpty() }
            )
        }.getOrNull()
    }
}

/** A saved file that passed its checksum and schema check. */
internal class CachedCdnFile(val body: ByteArray, val json: JSONObject, val meta: CdnFileMeta)

/**
 * Saved CDN files in `noBackupFilesDir/appsonair_iam/`: `{name}.json` (the body exactly as
 * downloaded) and `{name}.meta.json`. Each is written with AtomicFile, the body first, so the
 * metadata never points at a body that is not there. A body whose sha256 does not match its
 * metadata is treated as missing, and so is a file fetched for another app id than [appId], so a
 * build pointed at another app never shows this one's messages.
 */
internal class IamFileStore(private val dir: File, private val appId: String? = null) {

    fun load(resource: CdnResource): CachedCdnFile? {
        val meta = readMeta(resource) ?: return null
        val body = runCatching { AtomicFile(bodyFile(resource)).readFully() }.getOrElse {
            if (it !is FileNotFoundException) warn("$resource body unreadable", it)
            return null
        }
        if (sha256Hex(body) != meta.sha256) {
            warn("$resource body does not match its checksum — ignored")
            return null
        }
        val json = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull()
        val problem = if (json == null) "not JSON" else resource.validate(json)
        if (problem != null) {
            warn("$resource saved body invalid ($problem) — ignored")
            return null
        }
        return CachedCdnFile(body, json!!, meta)
    }

    fun readMeta(resource: CdnResource): CdnFileMeta? {
        val bytes = runCatching { AtomicFile(metaFile(resource)).readFully() }.getOrElse {
            if (it !is FileNotFoundException) warn("$resource metadata unreadable", it)
            return null
        }
        val meta = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull()
            ?.let(CdnFileMeta::fromJson)
            ?: run { warn("$resource metadata damaged — ignored"); return null }
        // Files saved before the app id was recorded are kept: they were written by this install.
        if (appId != null && meta.appId != null && meta.appId != appId) {
            warn("$resource belongs to another app id — ignored")
            return null
        }
        return meta
    }

    /** Body, then metadata. Returns false if either write failed; a failed body write leaves the old pair intact. */
    fun save(resource: CdnResource, body: ByteArray, meta: CdnFileMeta): Boolean =
        write(bodyFile(resource), body) && saveMeta(resource, meta)

    /** Metadata only: same body, new validators or check time. */
    fun saveMeta(resource: CdnResource, meta: CdnFileMeta): Boolean =
        write(metaFile(resource), meta.copy(appId = appId ?: meta.appId).toJson().toString().toByteArray(Charsets.UTF_8))

    private fun bodyFile(resource: CdnResource) = File(dir, "${resource.fileName}.json")
    private fun metaFile(resource: CdnResource) = File(dir, "${resource.fileName}.meta.json")

    private fun write(file: File, bytes: ByteArray): Boolean {
        dir.mkdirs()
        val atomic = AtomicFile(file)
        val out = runCatching { atomic.startWrite() }.getOrElse { warn("cannot write ${file.name}", it); return false }
        return try {
            out.write(bytes)
            atomic.finishWrite(out)
            true
        } catch (e: Exception) {
            atomic.failWrite(out)
            warn("cannot write ${file.name}", e)
            false
        }
    }

    private fun warn(message: String, t: Throwable? = null) =
        AppPushService.log("IAM: $message", LogLevel.WARN, t)

    companion object {
        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
