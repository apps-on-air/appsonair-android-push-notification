package com.appsonair.apppush.services

import android.content.Context
import com.appsonair.apppush.PushDeviceInfo
import com.appsonair.apppush.PushEventQueue
import com.appsonair.apppush.AppPushService
import com.appsonair.apppush.PushInternalHooks
import com.appsonair.apppush.PushNotifications
import com.appsonair.apppush.PushUser
import com.appsonair.apppush.LogLevel
import com.appsonair.apppush.iam.IamSubscriptionConfig
import com.appsonair.apppush.utils.StringConst
import org.json.JSONArray
import org.json.JSONObject


internal object PushSubscriptionService {

    private const val KEY_SUBSCRIPTION_ID = "subscription_id"

    @Volatile private var inFlight = false

    // Retries of a registration that failed for a reason worth retrying, in this process.
    private val RETRY_BACKOFF_MS = longArrayOf(5_000, 15_000, 45_000)
    private const val MAX_RETRY_AFTER_MS = 5 * 60_000L
    @Volatile private var retryAttempts = 0
    private val mainHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }

    // True while this process's subscription was registered with no push token and none has
    // been sent since. A token that turns up then is PATCHed onto it instead of re-registering.
    @Volatile private var registeredWithoutToken = false

    /**
     * The `enabled` value sent to the backend: the OS notification permission, but only once
     * there is a push token to deliver to. A device registered without a token (no Firebase,
     * token fetch failed) is not reachable by push whatever the permission says (P1).
     */
    fun enabledFor(context: Context): Boolean =
        !AppPushService.storage.getFcmToken().isNullOrBlank() && PushNotifications.permission(context)

    /** A subscription exists from a tokenless registration, and the token has not reached it yet. */
    fun hasTokenlessSubscription(): Boolean =
        registeredWithoutToken && !AppPushService.subscriptionId.isNullOrBlank()

    /** Sends a token that arrived after a tokenless registration: PATCH the token, then `enabled`. */
    fun attachToken(context: Context, token: String) {
        registeredWithoutToken = false
        AppPushService.log("Attaching push token to the tokenless subscription.", LogLevel.INFO)
        updateToken(token)
        updateEnabled(enabledFor(context))
    }

    /**
     * POST /subscriptions. Runs with or without a push token: IAM needs the subscription and its
     * response even when Firebase is missing or the token fetch failed (P1). Without a token it
     * sends `push_token: ""` and `enabled: false`; the token is PATCHed on when it arrives.
     */
    fun register(context: Context, reason: String) {
        val storage = AppPushService.storage

        synchronized(this) {
            if (inFlight) {
                AppPushService.log("Registration skipped ($reason) — one already in flight.", LogLevel.DEBUG)
                return
            }
            inFlight = true
        }

        // Close out a session left dangling by a kill/crash (never made it through
        // handleBackground()'s PATCH) before this device re-registers — otherwise it would sit
        // open on the backend indefinitely while the SDK moves on to a new one. This is a
        // PATCH-only close, never a POST, so it can never itself start a new session — register
        // proceeds afterward regardless of whether the close succeeded, failed, or was offline.
        PushSessionService.endStaleSessionIfNeeded {
            val payload = PushDeviceInfo.registrationPayload(context)
            val tagEditsAtSend = PushUser.tagEditCount
            val externalIdAtSend = AppPushService.externalId
            AppPushService.log("Registering device ($reason)...", LogLevel.INFO)

            PushApiService.post(StringConst.Subscriptions, JSONObject(payload)) { result ->
                inFlight = false
                when (result) {
                    is PushApiService.Result.Success -> {
                        val id = result.body
                            .optString(StringConst.SubscriptionIdKey)
                            .takeIf { it.isNotBlank() }

                    // Only an exact 200 clears it; any other outcome leaves it true so the
                    // next launch's registration still reports it.
                    if (result.code == 200) storage.isRegistrationRequired = false
                    retryAttempts = 0

                    replaceTagsFromResponse(result.body, tagEditsAtSend, "Registration")

                    val previousId = AppPushService.subscriptionId
                    if (id != null) {
                        AppPushService.subscriptionId = id
                        // Persisted so initialize() can restore it after a process kill —
                        // otherwise a cold-start notification tap is reported with a null
                        // subscription_id until this registration completes again.
                        storage.putString(KEY_SUBSCRIPTION_ID, id)
                        registeredWithoutToken =
                            (payload[StringConst.PushTokenKey] as? String).isNullOrBlank()
                    }

                        val sessionId = result.body.optString(StringConst.SessionIdResponseKey)
                            .takeIf { it.isNotBlank() }
                        if (sessionId != null) {
                            AppPushService.log(
                                "Registration ($reason): response carried sessionId=$sessionId — storing.",
                                LogLevel.INFO
                            )
                            PushSessionService.adoptFromRegistration(sessionId)
                        } else {
                            AppPushService.log(
                                "Registration ($reason): response had no sessionId — not stored.",
                                LogLevel.WARN
                            )
                        }

                    AppPushService.log(
                        "Device registered ($reason). subscriptionId=${id ?: "(none returned)"}",
                        LogLevel.INFO
                    )

                    // Open/click events held back for want of a subscription id (first install,
                    // or a tap that raced this registration) can go out now.
                    if (id != null) PushEventQueue.flush()

                    // external_id is not part of the registration payload, and login() can only
                    // PATCH it onto a subscription that already exists — so a login() made
                    // before this point never reached the backend and nothing retried it. That
                    // is reachable at startup (login() before the first registration) and in
                    // the logout -> re-register window, where an account switch would otherwise
                    // leave the device anonymous server-side until the next explicit login().
                    //
                    // Gated on the id having changed: an unchanged re-registration upserts the
                    // same subscription, which already carries the value.
                    val externalId = AppPushService.externalId
                    if (id != null && id != previousId && !externalId.isNullOrBlank()) {
                        AppPushService.log(
                            "Re-applying external id to subscription $id.",
                            LogLevel.INFO
                        )
                        updateExternalId(externalId)
                    }

                    // email is not in the payload either, and addEmail() before this point was
                    // skipped for the same reason — same re-apply, same gate.
                    val email = AppPushService.emails.firstOrNull()
                    if (id != null && id != previousId && email != null) {
                        AppPushService.log("Re-applying email to subscription $id.", LogLevel.INFO)
                        updateEmail(email)
                    }

                    if (id != null) syncFieldsChangedInFlight(context, payload)

                    if (id != null) PushInternalHooks.subscriptionIdChanged(previousId, id)
                    // Asked for a user who has left since: the messages picked for them are not for this one.
                    if (externalIdAtSend != AppPushService.externalId) result.body.remove(IamSubscriptionConfig.KEY_SPECIFIC_PEOPLE)
                    PushInternalHooks.subscriptionResponse(result.body)
                }

                    is PushApiService.Result.Failure -> {
                        if (result.retryable && retryAttempts < RETRY_BACKOFF_MS.size) {
                            val delayMs = (result.retryAfterMs ?: RETRY_BACKOFF_MS[retryAttempts])
                                .coerceAtMost(MAX_RETRY_AFTER_MS)
                            retryAttempts++
                            AppPushService.log(
                                "Registration failed ($reason) — ${result.message}. " +
                                    "Retrying in ${delayMs}ms ($retryAttempts/${RETRY_BACKOFF_MS.size}).",
                                LogLevel.WARN
                            )
                            mainHandler.postDelayed({ register(context, "retry") }, delayMs)
                        } else {
                            AppPushService.log(
                                "Registration failed ($reason) — ${result.message}. " +
                                    "Will retry on next app open.",
                                LogLevel.ERROR
                            )
                        }
                    }
                }
            }
        }
    }

    /**
     * Sends each registration field whose live value no longer matches what [sent] carried.
     *
     * The payload is built before the POST goes out, and an update made while it is in flight
     * is skipped for want of a subscription id — as is a register() call, which refuses to start
     * while one is in flight. Nothing would send those changes until the next cold start. The
     * reported case is a first install where the user taps Allow on the permission dialog shown
     * at launch: the subscription stays at enabled=false. Live state is read rather than a queue
     * of the skipped updates, so a value set and then undone in the window sends nothing.
     */
    private fun syncFieldsChangedInFlight(context: Context, sent: Map<String, Any>) {
        val enabled = enabledFor(context)
        if (sent[StringConst.EnabledKey] != enabled) {
            AppPushService.log("Permission changed during registration — syncing enabled=$enabled.", LogLevel.INFO)
            updateEnabled(enabled)
        }

        val token = AppPushService.storage.getFcmToken()
        if (!token.isNullOrBlank() && sent[StringConst.PushTokenKey] != token) {
            AppPushService.log("Push token changed during registration — syncing.", LogLevel.INFO)
            registeredWithoutToken = false
            updateToken(token)
        }

        val language = AppPushService.language
        if (sent[StringConst.LanguageKey] != language) {
            AppPushService.log("Language changed during registration — syncing $language.", LogLevel.INFO)
            updateLanguage(language)
        }

        val optedOut = AppPushService.isOptedOut
        if (sent["is_opted_out"] != optedOut) {
            AppPushService.log("Opt-out changed during registration — syncing is_opted_out=$optedOut.", LogLevel.INFO)
            if (optedOut) optOut() else optIn()
        }
    }

    /**
     * The `tags` map of a registration or session start response (D2) replaces the local tags, as [fetchTags] does (M28).
     * Scalar values are kept as text; other values are skipped. Left alone when the field is
     * missing or not an object, and when the host edited tags while the request was out, so a
     * local addTag() made in that window is not wiped.
     */
    internal fun replaceTagsFromResponse(body: JSONObject, tagEditsAtSend: Int, source: String) {
        if (!body.has(StringConst.TagsKey)) return
        val obj = body.optJSONObject(StringConst.TagsKey) ?: run {
            AppPushService.log("$source: tags is not an object — local tags kept.", LogLevel.WARN)
            return
        }
        if (PushUser.tagEditCount != tagEditsAtSend) {
            AppPushService.log("$source: tags changed locally during the request — local tags kept.", LogLevel.INFO)
            return
        }
        val tags = mutableMapOf<String, String>()
        obj.keys().forEach { key ->
            when (val v = obj.opt(key)) {
                is String, is Number, is Boolean -> tags[key] = v.toString()
                else -> AppPushService.log("$source: tag \"$key\" has no scalar value — skipped.", LogLevel.WARN)
            }
        }
        PushUser.replaceTags(tags)
        AppPushService.log("$source: tags replaced from response (${tags.size}).", LogLevel.DEBUG)
    }

    fun fetchTags(onResult: (Map<String, String>) -> Unit) {
        val subscriptionId = AppPushService.subscriptionId
        if (subscriptionId.isNullOrBlank()) {
            AppPushService.log("Fetch tags skipped — no subscription id yet.", LogLevel.DEBUG)
            postToMain(HashMap(AppPushService.tags), onResult)
            return
        }

        PushApiService.get("${StringConst.Subscriptions}/$subscriptionId/${StringConst.Tags}") { result ->
            when (result) {
                is PushApiService.Result.Success -> {
                    val tagsObj = result.body.optJSONObject(StringConst.TagsKey) ?: result.body
                    val tags = mutableMapOf<String, String>()
                    tagsObj.keys().forEach { key -> tags[key] = tagsObj.optString(key) }

                    PushUser.replaceTags(tags)
                    AppPushService.log("Tags fetched (${tags.size}).", LogLevel.INFO)
                    postToMain(tags, onResult)
                }

                is PushApiService.Result.Failure -> {
                    AppPushService.log(
                        "Fetch tags failed — ${result.message}. Returning local cache.",
                        LogLevel.ERROR
                    )
                    postToMain(HashMap(AppPushService.tags), onResult)
                }
            }
        }
    }

    private fun <T> postToMain(value: T, onResult: (T) -> Unit) {
        android.os.Handler(android.os.Looper.getMainLooper()).post { onResult(value) }
    }

    fun addTag(key: String, value: String) = addTags(mapOf(key to value))

    fun addTags(tags: Map<String, String>) = addKeyValues(StringConst.Tags, "tag", tags)

    /** POST one tag key to remove (`POST subscriptions/<id>/tags/remove`, one-element array body), from [PushUser.removeTag]. */
    fun removeTag(key: String) = removeTags(listOf(key))

    fun removeTags(keys: List<String>) = removeKeys(StringConst.Tags, "tag", keys)

    /** Aliases use the same endpoints and bodies as tags, under `subscriptions/<id>/alias`. */
    fun addAliases(aliases: Map<String, String>) =
        addKeyValues(StringConst.Alias, "alias", aliases)

    fun removeAliases(labels: List<String>) = removeKeys(StringConst.Alias, "alias", labels)

    /** `POST subscriptions/<id>/<segment>` with `[{"key","value"}...]` — shared by tags and aliases. */
    private fun addKeyValues(segment: String, label: String, entries: Map<String, String>) {
        if (entries.isEmpty()) return

        val subscriptionId = AppPushService.subscriptionId
        if (subscriptionId.isNullOrBlank()) {
            AppPushService.log(
                "Add $label(s) skipped (${entries.keys.joinToString()}) — no subscription id yet.",
                LogLevel.DEBUG
            )
            return
        }

        val body = JSONArray(
            entries.map { (key, value) ->
                JSONObject().put(StringConst.TagKey, key).put(StringConst.TagValueKey, value)
            }
        )
        val path = "${StringConst.Subscriptions}/$subscriptionId/$segment"

        PushApiService.post(path, body) { result ->
            when (result) {
                is PushApiService.Result.Success ->
                    AppPushService.log("$label(s) added (${entries.keys.joinToString()}).", LogLevel.INFO)

                is PushApiService.Result.Failure ->
                    AppPushService.log(
                        "Add $label(s) failed (${entries.keys.joinToString()}) — ${result.message}.",
                        LogLevel.ERROR
                    )
            }
        }
    }

    /** `POST subscriptions/<id>/<segment>/remove` with `{"keys": [...]}` — shared by tags and aliases. */
    private fun removeKeys(segment: String, label: String, keys: List<String>) {
        if (keys.isEmpty()) return

        val subscriptionId = AppPushService.subscriptionId
        if (subscriptionId.isNullOrBlank()) {
            AppPushService.log(
                "Remove $label(s) skipped (${keys.joinToString()}) — no subscription id yet.",
                LogLevel.DEBUG
            )
            return
        }

        val body = JSONObject().put(StringConst.TagKeysKey, JSONArray(keys))
        val path = "${StringConst.Subscriptions}/$subscriptionId/$segment/${StringConst.TagsRemove}"

        PushApiService.post(path, body) { result ->
            when (result) {
                is PushApiService.Result.Success ->
                    AppPushService.log("$label(s) removed (${keys.joinToString()}).", LogLevel.INFO)

                is PushApiService.Result.Failure ->
                    AppPushService.log(
                        "Remove $label(s) failed (${keys.joinToString()}) — ${result.message}.",
                        LogLevel.ERROR
                    )
            }
        }
    }

    fun optIn() = postOptState(StringConst.OptIn, optedIn = true)

    fun optOut() = postOptState(StringConst.OptOut, optedIn = false)

    private fun postOptState(segment: String, optedIn: Boolean) {
        val subscriptionId = AppPushService.subscriptionId
        if (subscriptionId.isNullOrBlank()) {
            AppPushService.log("Opt-${if (optedIn) "in" else "out"} skipped — no subscription id yet.", LogLevel.DEBUG)
            return
        }

        val path = "${StringConst.Subscriptions}/$subscriptionId/$segment"

        PushApiService.post(path, JSONObject()) { result ->
            when (result) {
                is PushApiService.Result.Success ->
                    AppPushService.log("Opted ${if (optedIn) "in" else "out"}.", LogLevel.INFO)

                is PushApiService.Result.Failure ->
                    AppPushService.log(
                        "Opt-${if (optedIn) "in" else "out"} failed — ${result.message}.",
                        LogLevel.ERROR
                    )
            }
        }
    }

    fun fetchOptedIn(onResult: (Boolean) -> Unit) {
        val subscriptionId = AppPushService.subscriptionId
        val localOptedIn = !AppPushService.isOptedOut
        if (subscriptionId.isNullOrBlank()) {
            AppPushService.log("Fetch opted-in skipped — no subscription id yet.", LogLevel.DEBUG)
            postToMain(localOptedIn, onResult)
            return
        }

        PushApiService.get("${StringConst.Subscriptions}/$subscriptionId/${StringConst.OptedIn}") { result ->
            when (result) {
                is PushApiService.Result.Success -> {
                    // camelCase per the contract; snake_case kept as a fallback.
                    val body = result.body
                    val optedIn = when {
                        body.has(StringConst.OptedInCamelKey) ->
                            body.optBoolean(StringConst.OptedInCamelKey, localOptedIn)
                        body.has(StringConst.OptedInKey) ->
                            body.optBoolean(StringConst.OptedInKey, localOptedIn)
                        else -> localOptedIn
                    }
                    PushUser.PushSubscription.replaceOptedIn(optedIn)
                    AppPushService.log("Opted-in fetched: $optedIn.", LogLevel.INFO)
                    postToMain(optedIn, onResult)
                }

                is PushApiService.Result.Failure -> {
                    AppPushService.log(
                        "Fetch opted-in failed — ${result.message}. Returning local cache.",
                        LogLevel.ERROR
                    )
                    postToMain(localOptedIn, onResult)
                }
            }
        }
    }

    fun updateLanguage(languageCode: String) {
        val subscriptionId = AppPushService.subscriptionId
        if (subscriptionId.isNullOrBlank()) {
            AppPushService.log(
                "Update language skipped ($languageCode) — no subscription id yet. " +
                    "The next registration will carry the current value.",
                LogLevel.DEBUG
            )
            return
        }

        val body = JSONObject().put(StringConst.LanguageKey, languageCode)
        val path = "${StringConst.Subscriptions}/$subscriptionId/${StringConst.Language}"

        PushApiService.patch(path, body) { result ->
            when (result) {
                is PushApiService.Result.Success ->
                    AppPushService.log("Language updated: $languageCode.", LogLevel.INFO)

                is PushApiService.Result.Failure ->
                    AppPushService.log(
                        "Update language failed ($languageCode) — ${result.message}.",
                        LogLevel.ERROR
                    )
            }
        }
    }

    fun updateEnabled(enabled: Boolean) =
        patchField(StringConst.EnabledKey, enabled, "permission (enabled=$enabled)")

    fun updateToken(token: String) =
        patchField(StringConst.PushTokenKey, token, "push token")

    fun updateExternalId(externalId: String) =
        patchField(StringConst.ExternalIdKey, externalId, "external id")

    /** `PATCH subscriptions/<id>` with `{"email": ...}`; null clears it. One email per subscription. */
    fun updateEmail(email: String?) =
        patchField(StringConst.EmailKey, email, "email")

    /**
     * Deletes the current subscription, then registers a fresh one, from [AppPushService.logout].
     *
     * The external id lives on the subscription row, so dropping the row is what detaches the
     * user; the registration that follows brings the device back as an anonymous subscriber
     * with a new id. A failed DELETE leaves the existing subscription untouched — re-registering
     * then would leave two live rows for one device.
     */
    fun deleteAndReregister(context: Context, reason: String) {
        val storage = AppPushService.storage
        val subscriptionId = AppPushService.subscriptionId
        if (subscriptionId.isNullOrBlank()) {
            AppPushService.log(
                "Subscription delete skipped ($reason) — no subscription id yet.",
                LogLevel.DEBUG
            )
            return
        }

        AppPushService.log("Deleting subscription ($reason)...", LogLevel.INFO)

        PushApiService.delete("${StringConst.Subscriptions}/$subscriptionId") { result ->
            when (result) {
                is PushApiService.Result.Success -> {
                    AppPushService.subscriptionId = null
                    registeredWithoutToken = false
                    storage.prefs.edit()
                        .remove(KEY_SUBSCRIPTION_ID)
                        .commit()
                    PushInternalHooks.subscriptionIdChanged(subscriptionId, null)
                    // The row is gone, so the registration below creates a new one — it must
                    // take the backend's direct insert, not the queued path, since login() and
                    // the event flush act on the new id as soon as it comes back.
                    storage.isRegistrationRequired = true

                    AppPushService.log(
                        "Subscription deleted ($reason). Registering a new one...",
                        LogLevel.INFO
                    )
                    register(context, reason)
                }

                is PushApiService.Result.Failure ->
                    AppPushService.log(
                        "Subscription delete failed ($reason) — ${result.message}. " +
                            "The existing subscription is unchanged.",
                        LogLevel.ERROR
                    )
            }
        }
    }

    private fun patchField(field: String, value: Any?, label: String) {
        val subscriptionId = AppPushService.subscriptionId
        if (subscriptionId.isNullOrBlank()) {
            AppPushService.log(
                "Update skipped ($label) — no subscription id yet. " +
                    "The next registration will carry the current value.",
                LogLevel.DEBUG
            )
            return
        }

        AppPushService.log("Updating $label...", LogLevel.INFO)
        val body = JSONObject().put(field, value ?: JSONObject.NULL)

        PushApiService.patch("${StringConst.Subscriptions}/$subscriptionId", body) { result ->
            when (result) {
                is PushApiService.Result.Success ->
                    AppPushService.log("Updated $label.", LogLevel.INFO)

                is PushApiService.Result.Failure ->
                    AppPushService.log(
                        "Update failed ($label) — ${result.message}. " +
                            "The next registration will carry the current value.",
                        LogLevel.ERROR
                    )
            }
        }
    }
}
