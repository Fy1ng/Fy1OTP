package com.fy1ng.fy1otp.alerts

import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings

enum class LiveUpdateSupportStatus {
    UNSUPPORTED_OS,
    ROM_NOT_EXPOSED,
    DISABLED_BY_USER,
    ENABLED,
}

data class LiveUpdateCapabilitySnapshot(
    val status: LiveUpdateSupportStatus,
    val summary: String,
    val canOpenPromotionSettings: Boolean,
)

/**
 * Dynamically probes runtime support for Android 16+ Promoted Ongoing Notifications ("Live Updates")
 * and optional overlay permission without ever hardcoding OEM brand promises.
 */
object LiveUpdateCapability {

    const val ANDROID_16_API_LEVEL = 36
    const val PERMISSION_POST_PROMOTED_NOTIFICATIONS =
        "android.permission.POST_PROMOTED_NOTIFICATIONS"
    const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"

    const val MSG_UNSUPPORTED_OS = "当前系统版本低于 Android 16，使用通用横幅通知"
    const val MSG_ROM_NOT_EXPOSED =
        "当前系统固件暂未开放原生实况通知权限，已自动回退通用通知/可选悬浮胶囊"
    const val MSG_DISABLED_BY_USER =
        "系统支持 Android 16 原生实况通知，前往系统通知权限开启后可置顶展示"
    const val MSG_ENABLED = "已启用 Android 16 原生实况通知（Live Updates）"

    fun evaluate(
        sdkInt: Int,
        isPermissionDeclaredBySystem: () -> Boolean,
        canPostPromotedNotifications: () -> Boolean,
    ): LiveUpdateCapabilitySnapshot {
        if (sdkInt < ANDROID_16_API_LEVEL) {
            return LiveUpdateCapabilitySnapshot(
                status = LiveUpdateSupportStatus.UNSUPPORTED_OS,
                summary = MSG_UNSUPPORTED_OS,
                canOpenPromotionSettings = false,
            )
        }

        val permissionExposed = try {
            isPermissionDeclaredBySystem()
        } catch (_: Throwable) {
            false
        }
        if (!permissionExposed) {
            return LiveUpdateCapabilitySnapshot(
                status = LiveUpdateSupportStatus.ROM_NOT_EXPOSED,
                summary = MSG_ROM_NOT_EXPOSED,
                canOpenPromotionSettings = false,
            )
        }

        val promotedEnabled = try {
            canPostPromotedNotifications()
        } catch (_: Throwable) {
            false
        }
        return if (promotedEnabled) {
            LiveUpdateCapabilitySnapshot(
                status = LiveUpdateSupportStatus.ENABLED,
                summary = MSG_ENABLED,
                canOpenPromotionSettings = true,
            )
        } else {
            LiveUpdateCapabilitySnapshot(
                status = LiveUpdateSupportStatus.DISABLED_BY_USER,
                summary = MSG_DISABLED_BY_USER,
                canOpenPromotionSettings = true,
            )
        }
    }

    fun probe(context: Context): LiveUpdateCapabilitySnapshot {
        return evaluate(
            sdkInt = Build.VERSION.SDK_INT,
            isPermissionDeclaredBySystem = {
                try {
                    context.packageManager.getPermissionInfo(
                        PERMISSION_POST_PROMOTED_NOTIFICATIONS,
                        0,
                    )
                    true
                } catch (_: PackageManager.NameNotFoundException) {
                    false
                } catch (_: Throwable) {
                    false
                }
            },
            canPostPromotedNotifications = {
                if (Build.VERSION.SDK_INT >= ANDROID_16_API_LEVEL) {
                    val nm = context.getSystemService(NotificationManager::class.java)
                    nm?.canPostPromotedNotifications() == true
                } else {
                    false
                }
            },
        )
    }

    fun canDrawOverlay(context: Context): Boolean {
        return try {
            Settings.canDrawOverlays(context)
        } catch (_: Throwable) {
            false
        }
    }
}
