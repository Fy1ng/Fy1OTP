package com.fy1ng.fy1otp.core

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Process
import android.provider.Settings

data class OemComponentTarget(
    val packageName: String,
    val className: String,
    val passPackageExtras: Boolean = false,
)

data class RomTroubleshootingGuide(
    val brandTitle: String,
    val autostartHint: String,
    val backgroundPowerHint: String,
    val recentsLockHint: String,
    val autostartTargets: List<OemComponentTarget> = emptyList(),
    val backgroundPowerTargets: List<OemComponentTarget> = emptyList(),
    val smsTips: List<String>,
)

/**
 * Device-aware background keep-alive (including OEM deep-link candidates + Recents task locking)
 * and SMS broadcast troubleshooting guidance for Android 13+ Restricted Settings and OEM protections.
 */
object RomGuide {

    fun detectForCurrentDevice(
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
        brand: String = Build.BRAND.orEmpty(),
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): RomTroubleshootingGuide {
        val tag = "$manufacturer $brand".lowercase()
        val restrictedTip = if (sdkInt >= 33) {
            "若安装本地 APK 后「短信权限」呈灰色提示受限: 打开系统「应用详情」-> 右上角菜单 -> 点击「允许受限制的设置」后再返回授权."
        } else {
            null
        }

        val rcsTip = "若运营商通过「5G 消息 / RCS」下发验证码, 系统不会触发普通短信广播; 可在系统网络或短信设置中关闭「5G 消息」降级为普通短信."

        val guide = when {
            tag.contains("xiaomi") || tag.contains("redmi") || tag.contains("poco") -> {
                RomTroubleshootingGuide(
                    brandTitle = "小米 / Redmi (HyperOS · MIUI)",
                    autostartHint = "在自启动管理中为 Fy1OTP 开启「允许自启动」.",
                    backgroundPowerHint = "在「应用详情 -> 省电策略」选择「无限制」.",
                    recentsLockHint = "上滑进入多任务(最近任务)界面, 长按 Fy1OTP 卡片点击「锁形图标」加锁.",
                    autostartTargets = listOf(
                        OemComponentTarget("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
                    ),
                    backgroundPowerTargets = listOf(
                        OemComponentTarget("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity", passPackageExtras = true),
                    ),
                    smsTips = listOf(
                        "若部分验证码收不到且未出现在动态中: 进入系统「应用详情 -> 权限管理」, 额外允许「通知类短信」权限.",
                        "如仍被系统拦截, 可在系统「短信 -> 设置」中关闭「验证码安全保护」开关.",
                        rcsTip,
                    ),
                )
            }
            tag.contains("vivo") || tag.contains("iqoo") -> {
                RomTroubleshootingGuide(
                    brandTitle = "vivo / iQOO (OriginOS)",
                    autostartHint = "在自启动管理(或应用详情 -> 权限 -> 自启动)中开启「允许自启动」.",
                    backgroundPowerHint = "在「应用详情 -> 电量」或「设置 -> 电池 -> 后台高耗电」中开启「允许后台高耗电」.",
                    recentsLockHint = "上滑悬停进入多任务(最近任务)界面, 下拉 Fy1OTP 卡片(或点右上角菜单选「锁定」)完成加锁.",
                    autostartTargets = listOf(
                        OemComponentTarget("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
                        OemComponentTarget("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"),
                        OemComponentTarget("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"),
                    ),
                    backgroundPowerTargets = listOf(
                        OemComponentTarget("com.vivo.abe", "com.vivo.applicationbehaviorengine.ui.ExcessivePowerManagerActivity"),
                        OemComponentTarget("com.iqoo.powersaving", "com.iqoo.powersaving.PowerSavingManagerActivity"),
                        OemComponentTarget("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"),
                    ),
                    smsTips = listOf(
                        "如需走零通知权限的标准短信广播: 打开系统「信息 -> 设置」, 关闭「智慧信息服务」「免费网络信息」「隐私保护 -> 验证码安全保护 / 财务信息保护」及「5G 消息」.",
                        "如需保留「智慧信息服务」卡片短信或 5G 消息: 可开启下方「系统信息通知兜底」开关并授予通知使用权.",
                        "如仍个别拦截, 可在系统「信息 -> 设置」中检查「骚扰拦截规则」.",
                    ),
                )
            }
            tag.contains("oppo") || tag.contains("oneplus") || tag.contains("realme") -> {
                RomTroubleshootingGuide(
                    brandTitle = "OPPO / 一加 / 真我 (ColorOS)",
                    autostartHint = "在自启动管理(或应用详情 -> 耗电管理)中开启「允许应用自启动」.",
                    backgroundPowerHint = "在「应用详情 -> 耗电管理」中开启「允许完全后台行为」.",
                    recentsLockHint = "进入多任务(最近任务)界面, 点击 Fy1OTP 卡片右上角菜单选择「锁定」加锁.",
                    autostartTargets = listOf(
                        OemComponentTarget("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
                        OemComponentTarget("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"),
                        OemComponentTarget("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"),
                    ),
                    backgroundPowerTargets = listOf(
                        OemComponentTarget("com.oplus.battery", "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity"),
                        OemComponentTarget("com.coloros.oppoguardelf", "com.coloros.powermanager.fuelgaue.PowerUsageModelActivity"),
                    ),
                    smsTips = listOf(
                        "若部分验证码收不到且未出现在动态中: 打开系统「信息 -> 右上角菜单 -> 设置 -> 隐私保护」, 关闭「验证码安全保护」开关.",
                        rcsTip,
                    ),
                )
            }
            tag.contains("huawei") || tag.contains("honor") -> {
                RomTroubleshootingGuide(
                    brandTitle = "华为 / 荣耀 (MagicOS · 鸿蒙)",
                    autostartHint = "在「应用启动管理」中关闭自动管理, 手动开启「允许自启动」.",
                    backgroundPowerHint = "在「应用启动管理」中勾选「允许后台活动」与「允许关联启动」.",
                    recentsLockHint = "进入多任务(最近任务)界面, 下拉 Fy1OTP 卡片出现锁形图标即完成后台加锁.",
                    autostartTargets = listOf(
                        OemComponentTarget("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
                        OemComponentTarget("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"),
                    ),
                    backgroundPowerTargets = listOf(
                        OemComponentTarget("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
                        OemComponentTarget("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"),
                    ),
                    smsTips = listOf(
                        "若部分验证码收不到且未出现在动态中: 打开系统「信息 -> 更多 -> 设置 -> 高级」, 关闭「验证码安全保护」开关.",
                        rcsTip,
                    ),
                )
            }
            else -> {
                RomTroubleshootingGuide(
                    brandTitle = "通用 Android 系统",
                    autostartHint = "若系统带有应用自启动管理, 请为 Fy1OTP 开启后台自启动.",
                    backgroundPowerHint = "在「应用详情 -> 电池」中选择「不受限制」以防息屏后服务挂起.",
                    recentsLockHint = "进入多任务(最近任务)界面锁定/固定 Fy1OTP 应用卡片, 避免一键清理结束进程.",
                    smsTips = listOf(rcsTip),
                )
            }
        }

        val combinedSmsTips = buildList {
            if (restrictedTip != null) add(restrictedTip)
            addAll(guide.smsTips)
        }
        return guide.copy(smsTips = combinedSmsTips)
    }

    /**
     * Attempts to launch the first resolvable OEM settings screen, falling back safely to
     * Android's standard App Details page if the ROM restricts direct component launch.
     * Returns true when a dedicated OEM page opened directly, false when App Details fallback was used.
     */
    fun openOemSettingsOrAppDetails(
        context: Context,
        targets: List<OemComponentTarget>,
    ): Boolean {
        val pm = context.packageManager
        for (target in targets) {
            try {
                val intent = Intent().apply {
                    component = ComponentName(target.packageName, target.className)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (target.passPackageExtras) {
                        putExtra("package_name", context.packageName)
                        putExtra("package_label", "Fy1OTP")
                    }
                }
                if (pm.resolveActivity(intent, 0) != null) {
                    context.startActivity(intent)
                    return true
                }
            } catch (_: Exception) {
                // Component not exported or blocked on this ROM version; try next candidate.
            }
        }

        try {
            val fallback = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", context.packageName, null)
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(fallback)
        } catch (_: Exception) {
        }
        return false
    }

    /**
     * Builds exact single-app sensitive-notification allow commands for both mobile-only Shizuku shell
     * and PC ADB, using the active OS userId and packageName dynamically.
     */
    fun buildSensitiveNotificationUnlockCommands(
        packageName: String,
        userId: Int = currentUserId(),
    ): Pair<String, String> {
        val localCmd = "cmd appops set --user $userId $packageName RECEIVE_SENSITIVE_NOTIFICATIONS allow"
        val adbCmd = "adb shell $localCmd"
        return localCmd to adbCmd
    }

    private fun currentUserId(): Int {
        return try {
            Process.myUid() / 100_000
        } catch (_: Exception) {
            0
        }
    }

    fun openNotificationListenerSettings(context: Context): Boolean {
        val candidates = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                add(
                    Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).apply {
                        putExtra(
                            Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                            com.fy1ng.fy1otp.service.SmsNotificationListenerService
                                .componentName(context)
                                .flattenToString(),
                        )
                    }
                )
            }
            add(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            add(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                }
            )
        }
        for (intent in candidates) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                return true
            } catch (_: Exception) {
            }
        }
        return false
    }

    /**
     * Safely attempts to open Android's Enhanced Notifications / Notification Assistant settings page,
     * falling back cleanly to Notification Listener or App Notification settings if OEM ROM removed it.
     */
    fun openEnhancedNotificationsOrSettings(context: Context): Boolean {
        val directTargets = listOf(
            Intent("android.settings.NOTIFICATION_ASSISTANT_SETTINGS"),
            Intent().setComponent(
                ComponentName(
                    "com.android.settings",
                    "com.android.settings.Settings\$NotificationAssistantSettingsActivity",
                )
            ),
            Intent().setComponent(
                ComponentName(
                    "com.android.settings",
                    "com.android.settings.notification.ConfigureNotificationSettings",
                )
            ),
        )
        for (intent in directTargets) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                return true
            } catch (_: Exception) {
            }
        }
        openNotificationListenerSettings(context)
        return false
    }
}
