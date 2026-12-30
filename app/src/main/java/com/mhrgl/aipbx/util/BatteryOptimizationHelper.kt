package com.mhrgl.aipbx.util

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import com.mhrgl.aipbx.R

/**
 * Cross-OEM battery optimization and background-survival helper.
 *
 * Standard Android Doze exemption (`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`) is not enough
 * on many vendor ROMs (Xiaomi HyperOS/MIUI, Huawei/Honor EMUI/MagicOS, Samsung One UI,
 * Oppo/Realme/OnePlus ColorOS/OxygenOS, Vivo FuntouchOS, Asus), and the global
 * `ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS` list often opens pre-filtered to "Not optimized"
 * so users cannot find AiPBX.
 *
 * This helper:
 * 1. Detects the device vendor cleanly from manufacturer/brand.
 * 2. Reports real-time Android battery-exemption status (`isIgnoringBatteryOptimizations`).
 * 3. Offers a one-tap system exemption request when restricted.
 * 4. Opens vendor-specific Autostart / Background Power screens with a reliable fallback to
 *    AiPBX's own App Info screen (`ACTION_APPLICATION_DETAILS_SETTINGS`).
 */
object BatteryOptimizationHelper {

    private const val TAG = "BatteryOptHelper"

    enum class DeviceVendor {
        SAMSUNG,
        XIAOMI,
        HUAWEI_HONOR,
        OPPO_REALME_ONEPLUS,
        VIVO,
        ASUS,
        SONY,
        GENERIC
    }

    data class ComponentTarget(val pkg: String, val cls: String)

    fun detectVendor(
        manufacturer: String? = Build.MANUFACTURER,
        brand: String? = Build.BRAND
    ): DeviceVendor {
        val m = manufacturer.orEmpty().trim().lowercase()
        val b = brand.orEmpty().trim().lowercase()
        val combined = "$m $b"
        return when {
            combined.contains("samsung") -> DeviceVendor.SAMSUNG
            combined.contains("xiaomi") || combined.contains("redmi") ||
                combined.contains("poco") || combined.contains("blackshark") -> DeviceVendor.XIAOMI
            combined.contains("huawei") || combined.contains("honor") -> DeviceVendor.HUAWEI_HONOR
            combined.contains("oppo") || combined.contains("realme") ||
                combined.contains("oneplus") -> DeviceVendor.OPPO_REALME_ONEPLUS
            combined.contains("vivo") || combined.contains("iqoo") -> DeviceVendor.VIVO
            combined.contains("asus") -> DeviceVendor.ASUS
            combined.contains("sony") -> DeviceVendor.SONY
            else -> DeviceVendor.GENERIC
        }
    }

    /** True for vendors that enforce extra OEM autostart/sleeping-app layers beyond Android Doze. */
    fun hasExtraOemRestrictions(vendor: DeviceVendor = detectVendor()): Boolean =
        vendor != DeviceVendor.GENERIC && vendor != DeviceVendor.SONY

    fun oemComponentTargets(vendor: DeviceVendor): List<ComponentTarget> = when (vendor) {
        DeviceVendor.XIAOMI -> listOf(
            ComponentTarget("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            ComponentTarget("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"),
            ComponentTarget("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsContainerManagementActivity")
        )
        DeviceVendor.HUAWEI_HONOR -> listOf(
            ComponentTarget("com.hihonor.systemmanager", "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
            ComponentTarget("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
            ComponentTarget("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"),
            ComponentTarget("com.huawei.systemmanager", "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity")
        )
        DeviceVendor.SAMSUNG -> listOf(
            ComponentTarget("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity"),
            ComponentTarget("com.samsung.android.lool", "com.samsung.android.sm.ui.battery.BatteryActivity"),
            ComponentTarget("com.samsung.android.sm", "com.samsung.android.sm.ui.battery.BatteryActivity")
        )
        DeviceVendor.OPPO_REALME_ONEPLUS -> listOf(
            ComponentTarget("com.oplus.battery", "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity"),
            ComponentTarget("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
            ComponentTarget("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"),
            ComponentTarget("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"),
            ComponentTarget("com.oneplus.security", "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity")
        )
        DeviceVendor.VIVO -> listOf(
            ComponentTarget("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
            ComponentTarget("com.iqoo.powersaving", "com.iqoo.powersaving.PowerSavingManagerActivity"),
            ComponentTarget("com.vivo.abe", "com.vivo.applicationbehaviorengine.ui.ExcessivePowerManagerActivity")
        )
        DeviceVendor.ASUS -> listOf(
            ComponentTarget("com.asus.mobilemanager", "com.asus.mobilemanager.powersaver.PowerSaverSettings"),
            ComponentTarget("com.asus.mobilemanager", "com.asus.mobilemanager.autostart.AutoStartActivity")
        )
        DeviceVendor.SONY, DeviceVendor.GENERIC -> emptyList()
    }

    @StringRes
    fun guideTitleRes(vendor: DeviceVendor): Int = when (vendor) {
        DeviceVendor.SAMSUNG -> R.string.samsung_guide_title
        DeviceVendor.XIAOMI -> R.string.battery_guide_xiaomi_title
        DeviceVendor.HUAWEI_HONOR -> R.string.battery_guide_huawei_title
        DeviceVendor.OPPO_REALME_ONEPLUS -> R.string.battery_guide_oppo_title
        DeviceVendor.VIVO -> R.string.battery_guide_vivo_title
        DeviceVendor.ASUS -> R.string.battery_guide_asus_title
        DeviceVendor.SONY, DeviceVendor.GENERIC -> R.string.battery_opt_title
    }

    @StringRes
    fun guideMessageRes(vendor: DeviceVendor, isAndroid14Plus: Boolean): Int = when (vendor) {
        DeviceVendor.SAMSUNG -> R.string.samsung_guide_message
        DeviceVendor.XIAOMI -> R.string.battery_guide_xiaomi_msg
        DeviceVendor.HUAWEI_HONOR -> R.string.battery_guide_huawei_msg
        DeviceVendor.OPPO_REALME_ONEPLUS -> R.string.battery_guide_oppo_msg
        DeviceVendor.VIVO -> R.string.battery_guide_vivo_msg
        DeviceVendor.ASUS -> R.string.battery_guide_asus_msg
        DeviceVendor.SONY, DeviceVendor.GENERIC ->
            if (isAndroid14Plus) R.string.battery_guide_android14_msg else R.string.battery_opt_msg
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    /** Opens the system one-tap "Allow AiPBX to ignore battery optimizations" prompt. */
    @SuppressLint("BatteryLife")
    fun requestDirectExemption(context: Context): Boolean {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
        }
        return tryStart(context, intent)
    }

    /** Opens AiPBX's own App Info page (Battery -> Unrestricted), reliable across all Android versions. */
    fun openAppDetailsSettings(context: Context): Boolean {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
        }
        return tryStart(context, intent) ||
            tryStart(context, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
    }

    /**
     * Opens the best available vendor-specific background/autostart screen, falling back directly
     * to AiPBX's App Info page (instead of the filtered global battery list where users lose the app).
     */
    fun openOemBackgroundSettings(
        context: Context,
        vendor: DeviceVendor = detectVendor()
    ): Boolean {
        val intents = mutableListOf<Intent>()
        for (target in oemComponentTargets(vendor)) {
            val intent = Intent().setComponent(ComponentName(target.pkg, target.cls))
            if (target.cls.endsWith("HiddenAppsConfigActivity")) {
                intent.putExtra("package_name", context.packageName)
                intent.putExtra("package_label", context.getString(R.string.app_name))
            }
            intents += intent
        }
        if (vendor == DeviceVendor.SAMSUNG) {
            intents += Intent("com.samsung.android.sm.ACTION_BATTERY")
        }
        for (intent in intents) {
            if (tryStart(context, intent)) {
                return true
            }
        }
        return openAppDetailsSettings(context)
    }

    /**
     * Shows a vendor-tailored guidance dialog with live status and one-tap actions:
     * - When restricted: primary button triggers the direct system exemption dialog (with OEM/App Info fallback).
     * - When already unrestricted: primary button opens vendor background/autostart settings (or App Info).
     */
    fun showBatteryDialog(activity: Activity) {
        val vendor = detectVendor()
        val exempt = isIgnoringBatteryOptimizations(activity)
        val extraOem = hasExtraOemRestrictions(vendor)
        val isAndroid14Plus = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE

        val statusLine = activity.getString(
            if (exempt) R.string.battery_dialog_status_ok else R.string.battery_dialog_status_restricted
        )
        val guideText = activity.getString(guideMessageRes(vendor, isAndroid14Plus))
        val message = "$statusLine\n\n$guideText"

        val builder = AlertDialog.Builder(activity)
            .setTitle(activity.getString(guideTitleRes(vendor)))
            .setMessage(message)
            .setNegativeButton(activity.getString(R.string.ui_close), null)

        if (!exempt) {
            builder.setPositiveButton(activity.getString(R.string.battery_btn_allow_now)) { _, _ ->
                if (!requestDirectExemption(activity)) {
                    openOemBackgroundSettings(activity, vendor)
                }
            }
            val secondaryLabel = if (extraOem) R.string.battery_btn_device_settings else R.string.battery_btn_app_info
            builder.setNeutralButton(activity.getString(secondaryLabel)) { _, _ ->
                if (extraOem) {
                    openOemBackgroundSettings(activity, vendor)
                } else {
                    openAppDetailsSettings(activity)
                }
            }
        } else if (extraOem) {
            builder.setPositiveButton(activity.getString(R.string.battery_btn_device_settings)) { _, _ ->
                openOemBackgroundSettings(activity, vendor)
            }
            builder.setNeutralButton(activity.getString(R.string.battery_btn_app_info)) { _, _ ->
                openAppDetailsSettings(activity)
            }
        } else {
            builder.setPositiveButton(activity.getString(R.string.battery_btn_app_info)) { _, _ ->
                openAppDetailsSettings(activity)
            }
        }

        builder.show()
    }

    private fun tryStart(context: Context, intent: Intent): Boolean {
        return try {
            if (context !is Activity) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            Log.d(TAG, "Battery intent failed: ${intent.component?.className ?: intent.action}")
            false
        }
    }
}
