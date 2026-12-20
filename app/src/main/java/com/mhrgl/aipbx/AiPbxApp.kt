package com.mhrgl.aipbx

import android.app.Activity
import android.app.Application
import android.os.Bundle
import com.mhrgl.aipbx.data.ChatWebSocketManager
import android.util.Log
import com.mhrgl.aipbx.data.ApiClient
import com.mhrgl.aipbx.data.AppPreferences
import com.mhrgl.aipbx.service.BackgroundModePolicy
import com.mhrgl.aipbx.service.FcmHelper
import com.mhrgl.aipbx.service.PbxForegroundService
import com.mhrgl.aipbx.service.SessionExpiry
import com.mhrgl.aipbx.util.L10n
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.util.Date

class AiPbxApp : Application() {
    /** Started (visible) activities; the user counts as online in chat while > 0. */
    private var startedActivities = 0

    override fun onCreate() {
        super.onCreate()
        // App language before any screen is created: English by default, Turkish when picked.
        L10n.init(this)

        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                val becameForeground = startedActivities++ == 0
                isInForeground = startedActivities > 0
                if (becameForeground) {
                    ChatWebSocketManager.instance.setActive(true)
                    try {
                        val prefs = AppPreferences.getInstance(this@AiPbxApp)
                        if (prefs.isLoggedIn) {
                            if (PbxForegroundService.isServiceRunning) {
                                PbxForegroundService.onAppForegroundChanged(true)
                            } else {
                                PbxForegroundService.start(this@AiPbxApp)
                            }
                        }
                    } catch (e: Exception) {
                        Log.w("AiPbxApp", "Could not notify service of foreground transition", e)
                    }
                }
            }
            override fun onActivityStopped(activity: Activity) {
                val becameBackground = startedActivities > 0 && --startedActivities == 0
                isInForeground = startedActivities > 0
                if (becameBackground) {
                    ChatWebSocketManager.instance.setActive(false)
                    PbxForegroundService.onAppForegroundChanged(false)
                }
            }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })

        // A session the server no longer accepts signs the app out (#17).
        ApiClient.onSessionRejected = { session, reason -> SessionExpiry.signOut(this, reason, session) }

        // Global Uncaught Exception Crash Logger
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val stackTrace = sw.toString()
                Log.e("AiPbxCrash", "FATAL CRASH: $stackTrace")

                val crashFile = File(filesDir, "last_crash.txt")
                crashFile.writeText("Zaman: ${Date()}\nThread: ${thread.name}\nHata: ${throwable.javaClass.name}\nMesaj: ${throwable.message}\n\nStack:\n$stackTrace")
            } catch (e: Exception) {
                Log.e("AiPbxCrash", "Crash log could not be written", e)
            }
            defaultHandler?.uncaughtException(thread, throwable)
        }

        // Only auto-start foreground service on process creation in Always-Connected mode;
        // in Battery-Friendly Push-to-Wake mode, foreground activities and incoming_call FCM wake it.
        try {
            val prefs = AppPreferences.getInstance(this)
            if (prefs.isLoggedIn) {
                FcmHelper.initIfConfigured(this)
                if (BackgroundModePolicy.shouldAutoStartServiceInBackground(
                        isLoggedIn = true,
                        pushWakeActive = BackgroundModePolicy.shouldUsePushWakeMode(prefs)
                    )
                ) {
                    PbxForegroundService.start(this)
                }
            }
        } catch (e: Exception) {
            Log.e("AiPbxApp", "Service start error in onCreate", e)
        }
    }

    companion object {
        /** True while one of the app's screens is visible. */
        @Volatile
        var isInForeground: Boolean = false
            private set
    }
}
