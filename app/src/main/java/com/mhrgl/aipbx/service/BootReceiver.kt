package com.mhrgl.aipbx.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.mhrgl.aipbx.data.AppPreferences

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        Log.d("BootReceiver", "Received broadcast: $action")
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            val pendingResult = goAsync()
            Thread {
                try {
                    val prefs = AppPreferences.getInstance(context)
                    if (prefs.isLoggedIn) {
                        FcmHelper.initIfConfigured(context, onTokenResult = { token ->
                            // No working FCM after all: the check below may already have relied on it.
                            if (token == null && prefs.isLoggedIn) {
                                PbxForegroundService.start(context.applicationContext)
                            }
                        })
                        if (BackgroundModePolicy.shouldAutoStartServiceInBackground(
                                isLoggedIn = true,
                                pushWakeActive = BackgroundModePolicy.shouldUsePushWakeMode(prefs)
                            )
                        ) {
                            Log.d("BootReceiver", "User is logged in (Always-Connected), starting PbxForegroundService...")
                            PbxForegroundService.start(context)
                        } else {
                            Log.d("BootReceiver", "Push-to-Wake mode active after boot; waiting for FCM or app launch.")
                        }
                    }
                } catch (e: Exception) {
                    Log.e("BootReceiver", "Error in boot receiver background task", e)
                } finally {
                    pendingResult.finish()
                }
            }.start()
        }
    }
}
