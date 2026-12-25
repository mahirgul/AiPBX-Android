package com.mhrgl.aipbx.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.mhrgl.aipbx.data.AppPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class ResurrectionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val appContext = context.applicationContext
        val action = intent.action
        val pending = goAsync()
        scope.launch {
            try {
                val prefs = AppPreferences.getInstance(appContext)
                if (!prefs.isLoggedIn || BackgroundModePolicy.shouldUsePushWakeMode(prefs)) {
                    Log.d(TAG, "Logged out or Push-to-Wake active, cancelling resurrection alarms.")
                    cancel(appContext)
                    return@launch
                }

                Log.d(TAG, "Resurrection receiver triggered: action=$action")

                // I-2: self-diagnosis (watchdog / background sleep interval check)
                val lastTs = prefs.lastResurrectionTimestamp
                val now = System.currentTimeMillis()
                if (lastTs > 0L) {
                    val diffMs = now - lastTs
                    val rebootedSince = SystemClock.elapsedRealtime() < diffMs
                    val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
                    val exempt = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && pm?.isIgnoringBatteryOptimizations(appContext.packageName) == true
                    if (diffMs > 20 * 60 * 1000L && !rebootedSince && !exempt) {
                        Log.w(TAG, "Gap detected in background execution: ${diffMs / 60000} mins elapsed! System is sleeping app.")
                        prefs.hasSleepingWarning = true
                    }
                }
                prefs.lastResurrectionTimestamp = now

                try {
                    if (!PbxForegroundService.isServiceRunning) {
                        Log.w(TAG, "PbxForegroundService is not running! Resurrecting service now...")
                        PbxForegroundService.start(appContext)
                    } else {
                        Log.d(TAG, "PbxForegroundService is alive. Triggering watchdog action...")
                        PbxForegroundService.startWithAction(appContext, PbxForegroundService.ACTION_WATCHDOG)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to resurrect or trigger watchdog on PbxForegroundService: ${e.message}")
                }

                schedule(appContext, RESURRECTION_INTERVAL_MS)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val TAG = "ResurrectionReceiver"
        const val ACTION_RESURRECTION = "com.mhrgl.aipbx.ACTION_RESURRECTION"
        const val REQUEST_CODE_RESURRECTION = 9001
        const val RESURRECTION_INTERVAL_MS = 120_000L // 2 minutes
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        fun schedule(context: Context, delayMs: Long = RESURRECTION_INTERVAL_MS) {
            val prefs = AppPreferences.getInstance(context)
            if (!prefs.isLoggedIn || BackgroundModePolicy.shouldUsePushWakeMode(prefs)) {
                cancel(context)
                return
            }

            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val intent = Intent(context, ResurrectionReceiver::class.java).apply {
                action = ACTION_RESURRECTION
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val pendingIntent = PendingIntent.getBroadcast(context, REQUEST_CODE_RESURRECTION, intent, flags)

            val triggerAtMillis = SystemClock.elapsedRealtime() + delayMs

            try {
                // Inexact Doze-friendly alarm: complies with Google Play Exact Alarm Policy (no SCHEDULE_EXACT_ALARM).
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtMillis, pendingIntent)
                } else {
                    alarmManager.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtMillis, pendingIntent)
                }
                Log.d(TAG, "Resurrection alarm scheduled in ${delayMs / 1000}s")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to schedule resurrection alarm", e)
            }
        }

        fun cancel(context: Context) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val intent = Intent(context, ResurrectionReceiver::class.java).apply {
                action = ACTION_RESURRECTION
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val pendingIntent = PendingIntent.getBroadcast(context, REQUEST_CODE_RESURRECTION, intent, flags)
            alarmManager.cancel(pendingIntent)
            Log.d(TAG, "Resurrection alarm cancelled")
        }
    }
}
