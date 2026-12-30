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
import com.mhrgl.aipbx.util.DiagnosticLogStore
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
        DiagnosticLogStore.init(this)
        DiagnosticLogStore.i("AiPbxApp", "Application onCreate (v${BuildConfig.VERSION_NAME}, API ${android.os.Build.VERSION.SDK_INT})")
        // App language before any screen is created: English by default, Turkish when picked.
        L10n.init(this)
        // Ensure notification channels exist even during cold-start Push-to-Wake / FCM delivery.
        PbxForegroundService.ensureNotificationChannels(this)

        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                val becameForeground = startedActivities++ == 0
                isInForeground = startedActivities > 0
                if (becameForeground) {
                    DiagnosticLogStore.i("AiPbxApp", "App moved to foreground")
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
                        DiagnosticLogStore.w("AiPbxApp", "Could not notify service of foreground transition", e)
                    }
                }
            }
            override fun onActivityStopped(activity: Activity) {
                val becameBackground = startedActivities > 0 && --startedActivities == 0
                isInForeground = startedActivities > 0
                if (becameBackground) {
                    DiagnosticLogStore.i("AiPbxApp", "App moved to background")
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
        ApiClient.onSessionRejected = { session, reason ->
            DiagnosticLogStore.w("AiPbxApp", "Session rejected by server: $reason")
            SessionExpiry.signOut(this, reason, session)
        }

        // Global Uncaught Exception Crash Logger
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val stackTrace = sw.toString()
                DiagnosticLogStore.e("AiPbxCrash", "FATAL CRASH on ${thread.name}", throwable)
                DiagnosticLogStore.flush()

                val crashFile = File(filesDir, "last_crash.txt")
                crashFile.writeText("Time: ${Date()}\nThread: ${thread.name}\nError: ${throwable.javaClass.name}\nMessage: ${throwable.message}\n\nStack:\n$stackTrace")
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
                val pushWake = BackgroundModePolicy.shouldUsePushWakeMode(prefs)
                if (BackgroundModePolicy.shouldAutoStartServiceInBackground(
                        isLoggedIn = true,
                        pushWakeActive = pushWake
                    )
                ) {
                    // Android 12+ (API 31+) forbids startForegroundService() from Application.onCreate()
                    // when the process wakes in the background (e.g., before BootReceiver or a push
                    // receiver receives its exemption). Each entry point (onActivityStarted,
                    // BootReceiver, ResurrectionReceiver, FCM) starts the service from an allowed context.
                    if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S) {
                        DiagnosticLogStore.i("AiPbxApp", "Auto-starting PbxForegroundService (Always-Connected mode)")
                        PbxForegroundService.start(this)
                    } else {
                        DiagnosticLogStore.d("AiPbxApp", "Deferring PbxForegroundService start to launching component (API ${android.os.Build.VERSION.SDK_INT})")
                    }
                } else {
                    DiagnosticLogStore.i("AiPbxApp", "Push-to-Wake mode active; deferring service start until foreground/FCM")
                }
            }
        } catch (e: Exception) {
            DiagnosticLogStore.e("AiPbxApp", "Service start error in onCreate", e)
        }
    }

    companion object {
        /** True while one of the app's screens is visible. */
        @Volatile
        var isInForeground: Boolean = false
            private set
    }
}
