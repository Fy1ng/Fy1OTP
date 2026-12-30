package com.fy1ng.fy1otp

import com.fy1ng.fy1otp.core.AppPreferences
import com.fy1ng.fy1otp.ui.MainUiState
import com.fy1ng.fy1otp.ui.NavTab
import com.fy1ng.fy1otp.ui.SystemPermissionSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MainUiArchitectureTest {

    @Test
    fun navTabsFollowStatusEmailActivitySettingsOrder() {
        assertEquals(
            listOf(NavTab.STATUS, NavTab.EMAIL, NavTab.ACTIVITY, NavTab.SETTINGS),
            NavTab.entries,
        )
        assertEquals("监听状态", NavTab.STATUS.label)
        assertEquals("邮箱监听", NavTab.EMAIL.label)
        assertEquals("转发动态", NavTab.ACTIVITY.label)
        assertEquals("偏好设置", NavTab.SETTINGS.label)
    }

    @Test
    fun keepAliveReadyOnlyWhenAllSixSystemAndOemChecksPassAndRevertsOnRevocation() {
        val basePerms = SystemPermissionSnapshot(
            receiveSmsGranted = true,
            notificationsGranted = true,
            ignoringBatteryOptimizations = true,
        )
        val basePrefs = AppPreferences(
            oemAutostartConfirmed = true,
            oemPowerUnrestrictedConfirmed = true,
            recentsLockConfirmed = true,
        )

        val ready = MainUiState(permissions = basePerms, preferences = basePrefs)
        assertEquals(6, ready.keepAliveCompletedCount)
        assertTrue(ready.isKeepAliveReady)

        // Missing any single OEM step keeps card on Home.
        val missingOem = ready.copy(preferences = basePrefs.copy(recentsLockConfirmed = false))
        assertEquals(5, missingOem.keepAliveCompletedCount)
        assertFalse(missingOem.isKeepAliveReady)

        // Revoking any OS permission immediately drops readiness back to false so Home surfaces warning again.
        val revokedBattery = ready.copy(permissions = basePerms.copy(ignoringBatteryOptimizations = false))
        assertEquals(5, revokedBattery.keepAliveCompletedCount)
        assertFalse(revokedBattery.isKeepAliveReady)

        val revokedSms = ready.copy(permissions = basePerms.copy(receiveSmsGranted = false))
        assertFalse(revokedSms.isKeepAliveReady)
    }
}
