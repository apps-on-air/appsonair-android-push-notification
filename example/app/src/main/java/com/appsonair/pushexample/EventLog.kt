package com.appsonair.pushexample

import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import com.appsonair.apppush.IInAppMessageClickListener
import com.appsonair.apppush.IInAppMessageLifecycleListener
import com.appsonair.apppush.InAppMessageDidDismissEvent
import com.appsonair.apppush.InAppMessageDidDisplayEvent
import com.appsonair.apppush.InAppMessageWillDismissEvent
import com.appsonair.apppush.InAppMessageWillDisplayEvent
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * The main screen's log. Kept outside the Activity: the SDK reports in-app messages and talks to
 * the backend before the screen exists, and while another screen is open.
 */
object EventLog {
    private val main = Handler(Looper.getMainLooper())
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val lines = StringBuilder()

    /** Gets the whole log, then each new line. Main thread. */
    var onText: ((String) -> Unit)? = null
        set(value) {
            field = value
            if (lines.isNotEmpty()) value?.invoke(lines.toString())
        }

    /** Any thread. */
    fun log(line: String) {
        main.post {
            val text = "${timeFormat.format(Date())}  $line\n"
            lines.append(text)
            onText?.invoke(text)
        }
    }
}

/** Writes every in-app message event to a log. */
class InAppEventLogger(private val log: (String) -> Unit) : IInAppMessageLifecycleListener {

    override fun onWillDisplay(event: InAppMessageWillDisplayEvent) = log("willDisplay ${event.message.messageId}")
    override fun onDidDisplay(event: InAppMessageDidDisplayEvent) = log("didDisplay ${event.message.messageId}")
    override fun onWillDismiss(event: InAppMessageWillDismissEvent) = log("willDismiss ${event.message.messageId} reason=${event.reason}")
    override fun onDidDismiss(event: InAppMessageDidDismissEvent) = log("didDismiss ${event.message.messageId} reason=${event.reason}")

    val clicks = IInAppMessageClickListener { event ->
        val r = event.result
        log(
            "click ${event.message.messageId} action=${r.actionId} type=${r.actionType} url=${r.url} " +
                "target=${r.urlTarget} page=${r.pageId} custom=${r.customName} data=${r.customData} inputs=${r.inputs} closes=${r.closingMessage}"
        )
    }
}

/**
 * Copies what the SDK exchanges with the AppsOnAir backend into a log: each request with its
 * body, each reply with its status and body, and the message file checks on the CDN.
 *
 * For this example only. The SDK writes these to Logcat at the VERBOSE level, and an app may
 * read its own Logcat lines without a permission.
 */
object BackendLog {
    private val request = Regex("^API: (GET|POST|PUT|PATCH|DELETE) https?://[^/]+(/.*)$")
    private val reply = Regex("^API ← (.*)$")
    private val failed = Regex("^API: (\\S+ \\S+ failed — .*)$")
    private val cdn = Regex("^IAM: (.*(\\(HEAD\\)| updated from ).*)$")
    private val pushToken = Regex("(\"push_token\"\\s*:\\s*\"[^\"]{12})[^\"]+")

    fun start(log: (String) -> Unit) {
        thread(isDaemon = true, name = "backend-log") {
            try {
                val logcat = ProcessBuilder("logcat", "--pid=${Process.myPid()}", "-v", "raw", "AppPushService:V", "*:S").start()
                var afterRequest = false
                logcat.inputStream.bufferedReader().forEachLine { line ->
                    val sent = request.find(line)
                    val text = when {
                        sent != null -> "→ ${sent.groupValues[1]} ${sent.groupValues[2]}"
                        afterRequest && line.startsWith("{") -> "body=$line"
                        line.startsWith("response body: ") -> "response=" + line.removePrefix("response body: ")
                        else -> (reply.find(line) ?: failed.find(line))?.let { "← ${it.groupValues[1]}" }
                            ?: cdn.find(line)?.let { "CDN ${it.groupValues[1]}" }
                    }
                    afterRequest = sent != null
                    // The push token is enough to send to this phone.
                    if (text != null) log(text.replace(pushToken, "$1…"))
                }
            } catch (e: Exception) {
                Log.w("ExampleApp", "Backend calls are not shown in the log: $e")
            }
        }
    }
}
