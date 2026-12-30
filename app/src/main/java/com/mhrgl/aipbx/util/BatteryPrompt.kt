package com.mhrgl.aipbx.util

import android.app.Activity
import com.mhrgl.aipbx.data.AppPreferences

/**
 * The system "stop optimising battery usage" request, shown automatically only
 * ONCE per installation. It used to open on every start of the dialer, so a
 * user who declined it (or whose phone does not keep the exemption) was asked
 * every time the app opened. Later it is reachable from Settings → Battery
 * optimisation.
 */
object BatteryPrompt {

    /** Returns true when the system request was opened now. */
    fun askOnce(activity: Activity): Boolean {
        val prefs = AppPreferences.getInstance(activity)
        if (prefs.batteryPromptShown) return false
        if (BatteryOptimizationHelper.isIgnoringBatteryOptimizations(activity)) return false
        prefs.batteryPromptShown = true
        return BatteryOptimizationHelper.requestDirectExemption(activity)
    }
}
