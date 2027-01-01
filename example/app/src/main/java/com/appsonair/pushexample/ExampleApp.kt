package com.appsonair.pushexample

import android.app.Application
import android.util.Log
import com.appsonair.apppush.AppPushService
import com.appsonair.apppush.LogLevel
import com.appsonair.apppush.PushInAppMessages

/**
 * initialize() must run before any other SDK call, which is why it lives here rather than in
 * an Activity — Application.onCreate() is the one place guaranteed to run first.
 *
 * There is no appId parameter: AppsOnAir Core reads the "AppsonairAppId" manifest meta-data.
 */
class ExampleApp : Application() {

    override fun onCreate() {
        super.onCreate()

        // Set the log level BEFORE initialize() or the initialization logs themselves are lost.
        AppPushService.Debug.logLevel = LogLevel.VERBOSE
        BackendLog.start(EventLog::log)

        AppPushService.initialize(this)

        // Here, not in an Activity: a message can show before or after the main screen does.
        val inAppEvents = InAppEventLogger(EventLog::log)
        PushInAppMessages.addLifecycleListener(inAppEvents)
        PushInAppMessages.addClickListener(inAppEvents.clicks)

        // Here, not in an Activity: a silent push can wake a killed app with no UI.
        // Runs on a background thread, so blocking work (network, disk) is safe here.
        AppPushService.setSilentPushListener { data ->
            Log.d("ExampleApp", "Silent push received: $data")
            EventLog.log("silent: $data")
        }
    }
}
