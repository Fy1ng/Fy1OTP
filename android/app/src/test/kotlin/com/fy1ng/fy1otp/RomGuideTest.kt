package com.fy1ng.fy1otp

import com.fy1ng.fy1otp.core.RomGuide
import org.junit.Assert.assertTrue
import org.junit.Test

class RomGuideTest {

    @Test
    fun allSupportedOemGuidesIncludeRecentsLockAndKeepAliveSteps() {
        val devices = listOf(
            Triple("vivo", "iQOO", "vivo / iQOO"),
            Triple("Xiaomi", "Redmi", "小米 / Redmi"),
            Triple("OPPO", "OnePlus", "OPPO"),
            Triple("HUAWEI", "HONOR", "华为 / 荣耀"),
            Triple("Google", "Pixel", "通用 Android"),
        )

        for ((manufacturer, brand, expectedTitle) in devices) {
            val guide = RomGuide.detectForCurrentDevice(
                manufacturer = manufacturer,
                brand = brand,
                sdkInt = 35,
            )
            assertTrue("Expected title containing $expectedTitle, got ${guide.brandTitle}", guide.brandTitle.contains(expectedTitle))
            assertTrue(
                "Expected Recents background lock hint for ${guide.brandTitle}: ${guide.recentsLockHint}",
                guide.recentsLockHint.contains("锁定") || guide.recentsLockHint.contains("加锁"),
            )
            assertTrue(
                "Expected non-empty power/autostart keep-alive hint for ${guide.brandTitle}",
                guide.backgroundPowerHint.isNotBlank(),
            )
            assertTrue(
                "Expected Android 13+ restricted settings tip and SMS/RCS tips for ${guide.brandTitle}",
                guide.smsTips.any { it.contains("受限制的设置") } && guide.smsTips.any { it.contains("5G") || it.contains("RCS") },
            )
        }
    }
}
