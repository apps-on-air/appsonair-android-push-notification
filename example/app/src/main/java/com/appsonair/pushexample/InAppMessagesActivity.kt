package com.appsonair.pushexample

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import com.appsonair.apppush.AppPushService
import com.appsonair.apppush.IInAppMessageClickListener
import com.appsonair.apppush.IInAppMessageLifecycleListener
import com.appsonair.apppush.InAppMessageDidDismissEvent
import com.appsonair.apppush.InAppMessageDidDisplayEvent
import com.appsonair.apppush.InAppMessageWillDismissEvent
import com.appsonair.apppush.InAppMessageWillDisplayEvent
import com.appsonair.apppush.PushInAppMessages
import com.appsonair.pushexample.databinding.ActivityInAppMessagesBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * In-app messages demo. Messages come from the AppsOnAir console: create one, then come back
 * here and set its trigger, or use Send test to push a preview to this device.
 *
 * "Open another screen" starts a second copy of this Activity, to check that a message on screen
 * follows the user to the next Activity without reloading.
 */
class InAppMessagesActivity : Activity() {

    private lateinit var binding: ActivityInAppMessagesBinding

    private val lifecycleListener = object : IInAppMessageLifecycleListener {
        override fun onWillDisplay(event: InAppMessageWillDisplayEvent) = log("willDisplay ${event.message.messageId}")
        override fun onDidDisplay(event: InAppMessageDidDisplayEvent) = log("didDisplay ${event.message.messageId}")
        override fun onWillDismiss(event: InAppMessageWillDismissEvent) = log("willDismiss ${event.message.messageId} reason=${event.reason}")
        override fun onDidDismiss(event: InAppMessageDidDismissEvent) = log("didDismiss ${event.message.messageId} reason=${event.reason}")
    }

    private val clickListener = IInAppMessageClickListener { event ->
        val r = event.result
        log(
            "click ${event.message.messageId} action=${r.actionId} type=${r.actionType} url=${r.url} " +
                "target=${r.urlTarget} page=${r.pageId} custom=${r.customName} data=${r.customData} closes=${r.closingMessage}"
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityInAppMessagesBinding.inflate(layoutInflater)
        setContentView(binding.root)

        PushInAppMessages.addLifecycleListener(lifecycleListener)
        PushInAppMessages.addClickListener(clickListener)
        PushInAppMessages.setLocationPermissionListener { granted -> log("location permission granted=$granted") }

        wire()
        log("paused=${PushInAppMessages.paused}")
    }

    override fun onDestroy() {
        super.onDestroy()
        PushInAppMessages.removeLifecycleListener(lifecycleListener)
        PushInAppMessages.removeClickListener(clickListener)
        // Leave the URL handler and location listener as the last screen set them: they are
        // process-wide, like the SDK's other settings.
    }

    private fun wire() = with(binding) {
        (DummyInAppMessages.all + DummyInAppMessages.pushPermission(this@InAppMessagesActivity)).forEach { sample ->
            sampleButtons.addView(Button(this@InAppMessagesActivity).apply {
                text = sample.label
                isAllCaps = false
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                setOnClickListener {
                    val shown = AppPushService.Debug.showInAppMessage(sample.json)
                    log(if (shown) "sample: ${sample.label}" else "sample ${sample.label} rejected (see Logcat)")
                }
            })
        }

        btnAddTrigger.setOnClickListener {
            val key = etTriggerKey.input() ?: return@setOnClickListener log("addTrigger: enter a key")
            val raw = etTriggerValue.input() ?: return@setOnClickListener log("addTrigger: enter a value")
            val value = parseValue(raw)
            PushInAppMessages.addTrigger(key, value)
            log("addTrigger($key, $value) [${value::class.simpleName}]")
        }
        btnRemoveTrigger.setOnClickListener {
            val key = etTriggerKey.input() ?: return@setOnClickListener log("removeTrigger: enter a key")
            PushInAppMessages.removeTrigger(key)
            log("removeTrigger($key)")
        }
        btnClearTriggers.setOnClickListener {
            PushInAppMessages.clearTriggers()
            log("clearTriggers()")
        }

        swPaused.isChecked = PushInAppMessages.paused
        swPaused.setOnCheckedChangeListener { _, checked ->
            PushInAppMessages.paused = checked
            log("paused=$checked")
        }

        swUrlHandler.setOnCheckedChangeListener { _, checked ->
            PushInAppMessages.setUrlHandler(
                if (checked) {
                    { result -> log("urlHandler took ${result.url} — the SDK opens nothing"); true }
                } else null
            )
            log(if (checked) "URL handler on: the app takes every URL" else "URL handler off: the SDK opens URLs")
        }

        btnOpenScreen.setOnClickListener {
            startActivity(Intent(this@InAppMessagesActivity, InAppMessagesActivity::class.java))
        }
    }

    /** "true"/"false" → Boolean, a number → Double, anything else → text. */
    private fun parseValue(raw: String): Any = when {
        raw.equals("true", ignoreCase = true) -> true
        raw.equals("false", ignoreCase = true) -> false
        else -> raw.toDoubleOrNull() ?: raw
    }

    private fun EditText.input(): String? = text.toString().trim().takeIf { it.isNotEmpty() }

    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    private fun log(line: String) = runOnUiThread {
        binding.tvLog.append("${timeFormat.format(Date())}  $line\n")
        binding.logScroll.post { binding.logScroll.fullScroll(android.view.View.FOCUS_DOWN) }
    }
}
