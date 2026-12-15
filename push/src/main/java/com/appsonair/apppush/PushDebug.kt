package com.appsonair.apppush

/**
 * Debug logging configuration.
 * Set AppPushService.Debug.logLevel = LogLevel.VERBOSE before initialize() for full logs.
 */
object PushDebug {
    /**
     * Current logging verbosity. Default is WARN, matching iOS: warnings show up in Logcat even
     * before the app sets a level (errors are always logged). The manifest meta-data
     * `com.appsonair.apppush.log_level` (none|fatal|error|warn|info|debug|verbose) sets it
     * without code, read when initialize() runs.
     */
    @JvmField
    var logLevel: LogLevel = LogLevel.WARN

    /** Set the logging verbosity. */
    @JvmStatic
    fun setLogLevel(level: LogLevel) {
        logLevel = level
    }

    /**
     * Shows an in-app message built by the app, for trying out templates and layouts without
     * the console. [messageJson] is one entry of the `inapp/{lang}.json` `messages` array
     * (`id`, `layout`, `html`, optional `style`, `pages`, `actions`).
     *
     * It is shown as a test preview: triggers, audience, schedule, frequency and the IAM switch
     * are ignored, no analytics are sent and nothing is counted. Lifecycle and click listeners
     * are still told. Call after initialize(). For development only.
     *
     * @return false when the JSON is not a valid message (the reason is logged) or the SDK is
     *   not initialized.
     */
    @JvmStatic
    fun showInAppMessage(messageJson: String): Boolean =
        com.appsonair.apppush.iam.IamRuntime.showLocalPreview(messageJson)
}
