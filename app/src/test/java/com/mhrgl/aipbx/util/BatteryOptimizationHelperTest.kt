package com.mhrgl.aipbx.util

import com.mhrgl.aipbx.R
import com.mhrgl.aipbx.util.BatteryOptimizationHelper.DeviceVendor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BatteryOptimizationHelperTest {

    @Test
    fun detectVendorRecognizesMajorOemsFromManufacturerAndBrand() {
        assertEquals(DeviceVendor.SAMSUNG, BatteryOptimizationHelper.detectVendor("samsung", "samsung"))
        assertEquals(DeviceVendor.XIAOMI, BatteryOptimizationHelper.detectVendor("Xiaomi", "Redmi"))
        assertEquals(DeviceVendor.XIAOMI, BatteryOptimizationHelper.detectVendor("Xiaomi", "POCO"))
        assertEquals(DeviceVendor.XIAOMI, BatteryOptimizationHelper.detectVendor("blackshark", "blackshark"))
        assertEquals(DeviceVendor.HUAWEI_HONOR, BatteryOptimizationHelper.detectVendor("HUAWEI", "HUAWEI"))
        assertEquals(DeviceVendor.HUAWEI_HONOR, BatteryOptimizationHelper.detectVendor("HONOR", "HONOR"))
        assertEquals(DeviceVendor.OPPO_REALME_ONEPLUS, BatteryOptimizationHelper.detectVendor("OPPO", "OPPO"))
        assertEquals(DeviceVendor.OPPO_REALME_ONEPLUS, BatteryOptimizationHelper.detectVendor("realme", "realme"))
        assertEquals(DeviceVendor.OPPO_REALME_ONEPLUS, BatteryOptimizationHelper.detectVendor("OnePlus", "OnePlus"))
        assertEquals(DeviceVendor.VIVO, BatteryOptimizationHelper.detectVendor("vivo", "vivo"))
        assertEquals(DeviceVendor.VIVO, BatteryOptimizationHelper.detectVendor("vivo", "iQOO"))
        assertEquals(DeviceVendor.ASUS, BatteryOptimizationHelper.detectVendor("asus", "asus"))
        assertEquals(DeviceVendor.SONY, BatteryOptimizationHelper.detectVendor("Sony", "Sony"))
        assertEquals(DeviceVendor.GENERIC, BatteryOptimizationHelper.detectVendor("Google", "google"))
        assertEquals(DeviceVendor.GENERIC, BatteryOptimizationHelper.detectVendor("motorola", "motorola"))
        assertEquals(DeviceVendor.GENERIC, BatteryOptimizationHelper.detectVendor(null, null))
    }

    @Test
    fun extraOemRestrictionsFlagMatchesVendorComponentTargets() {
        for (vendor in DeviceVendor.values()) {
            val targets = BatteryOptimizationHelper.oemComponentTargets(vendor)
            if (BatteryOptimizationHelper.hasExtraOemRestrictions(vendor)) {
                assertTrue("Expected OEM targets for $vendor", targets.isNotEmpty())
            } else {
                assertTrue("Expected no OEM targets for $vendor", targets.isEmpty())
            }
        }
        assertFalse(BatteryOptimizationHelper.hasExtraOemRestrictions(DeviceVendor.GENERIC))
        assertFalse(BatteryOptimizationHelper.hasExtraOemRestrictions(DeviceVendor.SONY))
        assertTrue(BatteryOptimizationHelper.hasExtraOemRestrictions(DeviceVendor.XIAOMI))
        assertTrue(BatteryOptimizationHelper.hasExtraOemRestrictions(DeviceVendor.HUAWEI_HONOR))
        assertTrue(BatteryOptimizationHelper.hasExtraOemRestrictions(DeviceVendor.SAMSUNG))
    }

    @Test
    fun guidesMapPerVendorAndAndroid14Generic() {
        assertEquals(R.string.samsung_guide_title, BatteryOptimizationHelper.guideTitleRes(DeviceVendor.SAMSUNG))
        assertEquals(R.string.battery_guide_xiaomi_title, BatteryOptimizationHelper.guideTitleRes(DeviceVendor.XIAOMI))
        assertEquals(R.string.battery_guide_huawei_title, BatteryOptimizationHelper.guideTitleRes(DeviceVendor.HUAWEI_HONOR))
        assertEquals(R.string.battery_guide_oppo_title, BatteryOptimizationHelper.guideTitleRes(DeviceVendor.OPPO_REALME_ONEPLUS))
        assertEquals(R.string.battery_guide_vivo_title, BatteryOptimizationHelper.guideTitleRes(DeviceVendor.VIVO))
        assertEquals(R.string.battery_guide_asus_title, BatteryOptimizationHelper.guideTitleRes(DeviceVendor.ASUS))
        assertEquals(R.string.battery_opt_title, BatteryOptimizationHelper.guideTitleRes(DeviceVendor.GENERIC))

        assertEquals(
            R.string.battery_guide_android14_msg,
            BatteryOptimizationHelper.guideMessageRes(DeviceVendor.GENERIC, isAndroid14Plus = true)
        )
        assertEquals(
            R.string.battery_opt_msg,
            BatteryOptimizationHelper.guideMessageRes(DeviceVendor.GENERIC, isAndroid14Plus = false)
        )
        assertEquals(
            R.string.battery_guide_xiaomi_msg,
            BatteryOptimizationHelper.guideMessageRes(DeviceVendor.XIAOMI, isAndroid14Plus = true)
        )
    }
}
