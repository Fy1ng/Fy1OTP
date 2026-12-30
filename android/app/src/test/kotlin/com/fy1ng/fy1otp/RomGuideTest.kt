package com.fy1ng.fy1otp

import android.app.NotificationManager
import android.content.Intent
import android.provider.Settings
import com.fy1ng.fy1otp.core.LaunchIntentSpec
import com.fy1ng.fy1otp.core.RomGuide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RomGuideTest {

    private val globalListActivities = setOf(
        "BgStartUpManagerActivity",
        "BgStartUpManager",
        "AddWhiteListActivity",
        "ExcessivePowerManagerActivity",
        "PowerSavingManagerActivity",
        "AutoStartManagementActivity",
        "StartupAppListActivity",
        "PowerUsageModelActivity",
        "StartupNormalAppListActivity",
        "ProtectActivity",
    )

    @Test
    fun allSupportedOemGuidesAvoidGlobalListsAndProvideSingleAppHintsAndRecentsLockSteps() {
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
                "Expected non-empty autostart & power keep-alive hints for ${guide.brandTitle}",
                guide.autostartHint.isNotBlank() && guide.backgroundPowerHint.isNotBlank(),
            )
            val allTargets = guide.autostartTargets + guide.backgroundPowerTargets
            for (target in allTargets) {
                assertTrue(
                    "Every OEM target for ${guide.brandTitle} must scope to a single app via package extra: $target",
                    !target.extraPackageKey.isNullOrBlank(),
                )
                assertFalse(
                    "Global all-app list activity must not be targeted for ${guide.brandTitle}: ${target.className}",
                    globalListActivities.any { banned -> target.className.endsWith(banned) },
                )
            }
            assertTrue(
                "Expected Android 13+ restricted settings tip and SMS/RCS tips for ${guide.brandTitle}",
                guide.smsTips.any { it.contains("受限制的设置") } && guide.smsTips.any { it.contains("5G") || it.contains("RCS") },
            )
        }
    }

    @Test
    fun vivoGuideUsesSoftPermissionDetailForAutostartAndDirectAppDetailsForPower() {
        val vivo = RomGuide.detectForCurrentDevice(manufacturer = "vivo", brand = "iQOO", sdkInt = 35)
        assertTrue(vivo.autostartTargets.isNotEmpty())
        val primaryAutostart = RomGuide.buildOemTargetIntentSpec(vivo.autostartTargets.first(), "com.fy1ng.fy1otp")
        assertEquals("secure.intent.action.softPermissionDetail", primaryAutostart.action)
        assertEquals("com.vivo.permissionmanager", primaryAutostart.componentPackage)
        assertEquals("com.vivo.permissionmanager.activity.SoftPermissionDetailActivity", primaryAutostart.componentClass)
        assertEquals("com.fy1ng.fy1otp", primaryAutostart.stringExtras["packagename"])
        assertTrue("vivo background power should land directly on App Details without global list targets", vivo.backgroundPowerTargets.isEmpty())
    }

    @Test
    fun xiaomiGuideUsesSingleAppPermEditorAndHiddenAppsConfig() {
        val xiaomi = RomGuide.detectForCurrentDevice(manufacturer = "Xiaomi", brand = "Redmi", sdkInt = 35)
        assertTrue(xiaomi.autostartTargets.size >= 2)
        val firstAutostart = RomGuide.buildOemTargetIntentSpec(xiaomi.autostartTargets.first(), "com.fy1ng.fy1otp")
        assertEquals("miui.intent.action.APP_PERM_EDITOR", firstAutostart.action)
        assertNull(firstAutostart.componentPackage)
        assertEquals(listOf(Intent.CATEGORY_DEFAULT), firstAutostart.categories)
        assertEquals("com.fy1ng.fy1otp", firstAutostart.stringExtras["extra_pkgname"])

        assertEquals(1, xiaomi.backgroundPowerTargets.size)
        val powerSpec = RomGuide.buildOemTargetIntentSpec(xiaomi.backgroundPowerTargets.first(), "com.fy1ng.fy1otp")
        assertEquals("com.miui.powerkeeper", powerSpec.componentPackage)
        assertEquals("com.miui.powerkeeper.ui.HiddenAppsConfigActivity", powerSpec.componentClass)
        assertEquals("com.fy1ng.fy1otp", powerSpec.stringExtras["package_name"])
        assertEquals("Fy1OTP", powerSpec.stringExtras["package_label"])
    }

    @Test
    fun notificationAndBatteryFallbackSpecsAttachAospHighlightKeys() {
        val pkg = "com.fy1ng.fy1otp"
        val listenerClass = "com.fy1ng.fy1otp.service.SmsNotificationListenerService"
        val flattened = "$pkg/$listenerClass"

        val api35NotifSpecs = RomGuide.buildNotificationListenerIntentSpecs(pkg, listenerClass, sdkInt = 35)
        assertEquals(3, api35NotifSpecs.size)
        assertEquals(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS, api35NotifSpecs[0].action)
        assertEquals(flattened, api35NotifSpecs[0].stringExtras[Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME])
        assertEquals(flattened, api35NotifSpecs[0].highlightKey)
        assertEquals(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS, api35NotifSpecs[1].action)
        assertEquals(flattened, api35NotifSpecs[1].highlightKey)
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, api35NotifSpecs[2].action)
        assertEquals(pkg, api35NotifSpecs[2].stringExtras[Settings.EXTRA_APP_PACKAGE])

        val api29NotifSpecs = RomGuide.buildNotificationListenerIntentSpecs(pkg, listenerClass, sdkInt = 29)
        assertEquals(2, api29NotifSpecs.size)
        assertEquals(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS, api29NotifSpecs[0].action)
        assertEquals(flattened, api29NotifSpecs[0].highlightKey)

        val batterySpecs = RomGuide.buildBatteryOptimizationIntentSpecs(pkg)
        assertEquals(3, batterySpecs.size)
        assertEquals(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, batterySpecs[0].action)
        assertEquals("package:$pkg", batterySpecs[0].dataUri)
        assertEquals(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, batterySpecs[1].action)
        assertEquals(pkg, batterySpecs[1].highlightKey)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, batterySpecs[2].action)
        assertEquals("package:$pkg", batterySpecs[2].dataUri)
    }

    @Test
    fun tryLaunchSpecsFallsThroughBlockedCandidatesAndStopsOnFirstSuccess() {
        val attempted = mutableListOf<String?>()
        val specs = listOf(
            LaunchIntentSpec(action = "first.blocked"),
            LaunchIntentSpec(action = "second.ok"),
            LaunchIntentSpec(action = "third.unreached"),
        )
        val launched = RomGuide.tryLaunchSpecs(specs) { spec ->
            attempted += spec.action
            if (spec.action == "first.blocked") {
                throw SecurityException("not exported")
            }
        }
        assertTrue(launched)
        assertEquals(listOf("first.blocked", "second.ok"), attempted)

        val allBlocked = RomGuide.tryLaunchSpecs(listOf(LaunchIntentSpec(action = "only.blocked"))) {
            throw SecurityException("denied")
        }
        assertFalse(allBlocked)
    }

    @Test
    fun notificationChannelSettingsSpecsAndImportanceHiddenCheckFollowExactContract() {
        val pkg = "com.fy1ng.fy1otp"
        val channelId = "fy1otp_relay_fgs"

        val specs = RomGuide.buildNotificationChannelIntentSpecs(pkg, channelId)
        assertEquals(3, specs.size)

        assertEquals(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS, specs[0].action)
        assertEquals(pkg, specs[0].stringExtras[Settings.EXTRA_APP_PACKAGE])
        assertEquals(channelId, specs[0].stringExtras[Settings.EXTRA_CHANNEL_ID])

        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, specs[1].action)
        assertEquals(pkg, specs[1].stringExtras[Settings.EXTRA_APP_PACKAGE])

        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, specs[2].action)
        assertEquals("package:$pkg", specs[2].dataUri)

        assertTrue(RomGuide.isChannelImportanceHidden(NotificationManager.IMPORTANCE_NONE))
        assertFalse(RomGuide.isChannelImportanceHidden(null))
        assertFalse(RomGuide.isChannelImportanceHidden(NotificationManager.IMPORTANCE_LOW))
        assertFalse(RomGuide.isChannelImportanceHidden(NotificationManager.IMPORTANCE_DEFAULT))
        assertFalse(RomGuide.isChannelImportanceHidden(NotificationManager.IMPORTANCE_HIGH))
    }
}
