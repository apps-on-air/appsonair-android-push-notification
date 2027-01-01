package com.appsonair.pushexample

import android.app.Activity
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams.MATCH_PARENT
import android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
import com.appsonair.apppush.AppPushService
import com.appsonair.apppush.PushInAppMessages
import com.appsonair.pushexample.databinding.ActivityTriggerDemoBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * One button per triggered message, as a real app would set triggers from its own events.
 *
 * Opening this screen sets a trigger too (`screen = demo_messages`): that is how an app shows a
 * message when the user navigates to a certain screen. Each message must be live in the console.
 */
class TriggerDemoActivity : Activity() {

    private class Demo(val label: String, val key: String, val value: Any)

    private val mainDemos = listOf(
        Demo("Rate the app", "demo", "rate"),
        Demo("Play a video", "demo", "video"),
        Demo("Buy Pro subscription", "plan", "pro"),
        Demo("Carousel", "demo", "carousel"),
        Demo("Animation", "demo", "launch")
    )

    private val moreDemos = listOf(
        Demo("Welcome tour", "demo", "welcome"),
        Demo("Top banner (closes itself)", "demo", "build"),
        Demo("Update card", "demo", "codepush"),
        Demo("Old app version: shows a banner", "app_build", 180),
        Demo("Latest app version: shows nothing", "app_build", 212),
        Demo("Ask for notifications", "demo", "notify"),
        Demo("Two messages in a queue", "demo", "queue")
    )

    private val wheel = Demo("Spin the wheel", "demo", "spin")

    /** The wheel message has a version in each of these. Any other language gets its default, English. */
    private val languages = listOf("English" to "en", "हिन्दी" to "hi", "ગુજરાતી" to "gu", "العربية" to "ar")

    private lateinit var binding: ActivityTriggerDemoBinding

    private val events = InAppEventLogger(::log)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityTriggerDemoBinding.inflate(layoutInflater)
        setContentView(binding.root)

        PushInAppMessages.addLifecycleListener(events)
        PushInAppMessages.addClickListener(events.clicks)

        mainDemos.forEach { addButton(binding.mainButtons, it) }
        moreDemos.forEach { addButton(binding.moreButtons, it) }

        languages.forEach { (name, code) ->
            binding.languageButtons.addView(Button(this).apply {
                text = name
                isAllCaps = false
                layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                setOnClickListener {
                    AppPushService.User.setLanguage(code)
                    log("setLanguage($code)")
                    fire(wheel)
                }
            })
        }

        // The user navigated here. The same value again (rotation) changes nothing.
        PushInAppMessages.addTrigger(SCREEN_KEY, SCREEN_NAME)
        log("screen opened: addTrigger($SCREEN_KEY, $SCREEN_NAME)")
    }

    override fun onDestroy() {
        super.onDestroy()
        // The user left, so the message can show again on the next visit.
        if (isFinishing) PushInAppMessages.removeTrigger(SCREEN_KEY)
        PushInAppMessages.removeLifecycleListener(events)
        PushInAppMessages.removeClickListener(events.clicks)
    }

    private fun addButton(parent: LinearLayout, demo: Demo) {
        parent.addView(Button(this).apply {
            text = getString(R.string.trigger_demo_button, demo.label, demo.key, demo.value.toString())
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            setOnClickListener { fire(demo) }
        })
    }

    /** Setting a trigger to the value it already has does nothing, so remove the last one first. */
    private fun fire(demo: Demo) {
        (mainDemos + moreDemos + wheel).map { it.key }.distinct().forEach(PushInAppMessages::removeTrigger)
        PushInAppMessages.addTrigger(demo.key, demo.value)
        log("addTrigger(${demo.key}, ${demo.value})")
    }

    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    private fun log(line: String) = runOnUiThread {
        binding.tvLog.append("${timeFormat.format(Date())}  $line\n")
        binding.logScroll.post { binding.logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private companion object {
        const val SCREEN_KEY = "screen"
        const val SCREEN_NAME = "demo_messages"
    }
}
