package com.mhrgl.aipbx.util

import android.content.Context

/** Backwards-compatible delegate; full cross-OEM handling lives in [BatteryOptimizationHelper]. */
object SamsungPowerManagerHelper {

    val isSamsungDevice: Boolean
        get() = BatteryOptimizationHelper.detectVendor() == BatteryOptimizationHelper.DeviceVendor.SAMSUNG

    fun openBatterySettings(context: Context): Boolean =
        BatteryOptimizationHelper.openOemBackgroundSettings(context)
}
