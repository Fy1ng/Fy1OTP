package com.fy1ng.fy1otp.core

import android.annotation.SuppressLint
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.provider.Settings

/**
 * Single-app OEM settings deep-link target. Every candidate MUST scope directly to Fy1OTP
 * (via package extra or action targeting our app) rather than opening a global all-app list.
 */
data class OemComponentTarget(
    val packageName: String = "",
    val className: String = "",
    val action: String? = null,
    val extraPackageKey: String? = null,
    val extraLabelKey: String? = null,
    val addDefaultCategory: Boolean = false,
)

/**
 * Pure-Kotlin representation of an outgoing settings Intent so JVM unit tests can assert
 * exact actions, component names, extras, and AOSP list-highlight arguments directly.
 */
data class LaunchIntentSpec(
    val action: String? = null,
    val componentPackage: String? = null,
    val componentClass: String? = null,
    val dataUri: String? = null,
    val categories: List<String> = emptyList(),
    val stringExtras: Map<String, String> = emptyMap(),
    val highlightKey: String? = null,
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
 * Device-aware background keep-alive (zero-scroll per-app OEM deep links, App Details direct
 * landing, AOSP Settings highlight extras on list fallbacks, and Recents task locking)
 * and SMS broadcast troubleshooting guidance for Android 13+ Restricted Settings and OEM protections.
 */
object RomGuide {

    const val EXTRA_SETTINGS_FRAGMENT_ARG_KEY = ":settings:fragment_args_key"
    const val EXTRA_SETTINGS_SHOW_FRAGMENT_ARGS = ":settings:show_fragment_args"
    const val ACTION_MANAGE_APP_PROMOTED_NOTIFICATIONS =
        "android.settings.MANAGE_APP_PROMOTED_NOTIFICATIONS"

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
                    autostartHint = "直达 Fy1OTP 权限/应用详情页, 开启「自启动」即可 (无需在应用总表翻找).",
                    backgroundPowerHint = "直达 Fy1OTP 省电策略页 (或应用详情 -> 省电策略), 选择「无限制」.",
                    recentsLockHint = "上滑进入多任务(最近任务)界面, 长按 Fy1OTP 卡片点击「锁形图标」加锁.",
                    autostartTargets = listOf(
                        OemComponentTarget(
                            action = "miui.intent.action.APP_PERM_EDITOR",
                            extraPackageKey = "extra_pkgname",
                            addDefaultCategory = true,
                        ),
                        OemComponentTarget(
                            packageName = "com.miui.securitycenter",
                            className = "com.miui.permcenter.permissions.PermissionsEditorActivity",
                            extraPackageKey = "extra_pkgname",
                        ),
                        OemComponentTarget(
                            packageName = "com.miui.securitycenter",
                            className = "com.miui.appmanager.ApplicationsDetailsActivity",
                            extraPackageKey = "package_name",
                        ),
                    ),
                    backgroundPowerTargets = listOf(
                        OemComponentTarget(
                            packageName = "com.miui.powerkeeper",
                            className = "com.miui.powerkeeper.ui.HiddenAppsConfigActivity",
                            extraPackageKey = "package_name",
                            extraLabelKey = "package_label",
                        ),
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
                    autostartHint = "直达 Fy1OTP 权限/应用信息页, 点「权限 -> 自启动」开启即可 (无需在应用总表翻找).",
                    backgroundPowerHint = "直达 Fy1OTP 应用信息页, 点「电量 / 耗电管理」选择「允许后台高耗电」即可 (无需在总表翻找).",
                    recentsLockHint = "上滑悬停进入多任务(最近任务)界面, 下拉 Fy1OTP 卡片(或点右上角菜单选「锁定」)完成加锁.",
                    autostartTargets = listOf(
                        OemComponentTarget(
                            packageName = "com.vivo.permissionmanager",
                            className = "com.vivo.permissionmanager.activity.SoftPermissionDetailActivity",
                            action = "secure.intent.action.softPermissionDetail",
                            extraPackageKey = "packagename",
                        ),
                        OemComponentTarget(
                            action = "secure.intent.action.softPermissionDetail",
                            extraPackageKey = "packagename",
                        ),
                        OemComponentTarget(
                            packageName = "com.iqoo.secure",
                            className = "com.iqoo.secure.safeguard.SoftPermissionDetailActivity",
                            extraPackageKey = "packagename",
                        ),
                    ),
                    // vivo OriginOS exposes per-app battery control inside Fy1OTP's own App Details page
                    // without scrolling through the global ExcessivePowerManagerActivity list.
                    backgroundPowerTargets = emptyList(),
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
                    autostartHint = "直达 Fy1OTP 应用信息页, 点「耗电管理」开启「允许应用自启动」即可 (无需在总表翻找).",
                    backgroundPowerHint = "直达 Fy1OTP 应用信息页, 点「耗电管理」开启「允许完全后台行为」即可 (无需在总表翻找).",
                    recentsLockHint = "进入多任务(最近任务)界面, 点击 Fy1OTP 卡片右上角菜单选择「锁定」加锁.",
                    autostartTargets = emptyList(),
                    backgroundPowerTargets = emptyList(),
                    smsTips = listOf(
                        "若部分验证码收不到且未出现在动态中: 打开系统「信息 -> 右上角菜单 -> 设置 -> 隐私保护」, 关闭「验证码安全保护」开关.",
                        rcsTip,
                    ),
                )
            }
            tag.contains("huawei") || tag.contains("honor") -> {
                RomTroubleshootingGuide(
                    brandTitle = "华为 / 荣耀 (MagicOS · 鸿蒙)",
                    autostartHint = "直达 Fy1OTP 应用信息页, 点「耗电详情 -> 应用启动管理」, 关闭自动管理并开启「允许自启动」.",
                    backgroundPowerHint = "直达 Fy1OTP 应用信息页, 点「耗电详情 -> 应用启动管理」, 勾选「允许后台活动」与「允许关联启动」.",
                    recentsLockHint = "进入多任务(最近任务)界面, 下拉 Fy1OTP 卡片出现锁形图标即完成后台加锁.",
                    autostartTargets = emptyList(),
                    backgroundPowerTargets = emptyList(),
                    smsTips = listOf(
                        "若部分验证码收不到且未出现在动态中: 打开系统「信息 -> 更多 -> 设置 -> 高级」, 关闭「验证码安全保护」开关.",
                        rcsTip,
                    ),
                )
            }
            else -> {
                RomTroubleshootingGuide(
                    brandTitle = "通用 Android 系统",
                    autostartHint = "直达 Fy1OTP 应用信息页; 若系统带有自启动开关, 请开启后台自启动.",
                    backgroundPowerHint = "直达 Fy1OTP 应用信息页, 点「电池」选择「不受限制」以防息屏后服务挂起.",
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

    fun buildOemTargetIntentSpec(
        target: OemComponentTarget,
        packageName: String,
        appLabel: String = "Fy1OTP",
    ): LaunchIntentSpec {
        val extras = buildMap {
            target.extraPackageKey?.takeIf { it.isNotBlank() }?.let { put(it, packageName) }
            target.extraLabelKey?.takeIf { it.isNotBlank() }?.let { put(it, appLabel) }
        }
        return LaunchIntentSpec(
            action = target.action?.takeIf { it.isNotBlank() },
            componentPackage = target.packageName.takeIf { it.isNotBlank() },
            componentClass = target.className.takeIf { it.isNotBlank() },
            categories = if (target.addDefaultCategory) listOf(Intent.CATEGORY_DEFAULT) else emptyList(),
            stringExtras = extras,
        )
    }

    fun buildAppDetailsIntentSpec(packageName: String): LaunchIntentSpec {
        return LaunchIntentSpec(
            action = Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            dataUri = "package:$packageName",
        )
    }

    fun buildNotificationListenerIntentSpecs(
        packageName: String,
        listenerClassName: String,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): List<LaunchIntentSpec> {
        val flattenedComponent = "$packageName/$listenerClassName"
        return buildList {
            if (sdkInt >= Build.VERSION_CODES.R) {
                add(
                    LaunchIntentSpec(
                        action = Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS,
                        stringExtras = mapOf(
                            Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME to flattenedComponent,
                        ),
                        highlightKey = flattenedComponent,
                    )
                )
            }
            add(
                LaunchIntentSpec(
                    action = Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS,
                    highlightKey = flattenedComponent,
                )
            )
            add(
                LaunchIntentSpec(
                    action = Settings.ACTION_APP_NOTIFICATION_SETTINGS,
                    stringExtras = mapOf(Settings.EXTRA_APP_PACKAGE to packageName),
                )
            )
        }
    }

    @SuppressLint("BatteryLife")
    fun buildBatteryOptimizationIntentSpecs(packageName: String): List<LaunchIntentSpec> {
        return listOf(
            LaunchIntentSpec(
                action = Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                dataUri = "package:$packageName",
            ),
            LaunchIntentSpec(
                action = Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS,
                highlightKey = packageName,
            ),
            buildAppDetailsIntentSpec(packageName),
        )
    }

    internal fun tryLaunchSpecs(
        specs: List<LaunchIntentSpec>,
        launcher: (LaunchIntentSpec) -> Unit,
    ): Boolean {
        for (spec in specs) {
            try {
                launcher(spec)
                return true
            } catch (_: Exception) {
                // Component not exported, blocked on this ROM, or action unavailable; try next candidate.
            }
        }
        return false
    }

    private fun toAndroidIntent(spec: LaunchIntentSpec): Intent {
        return Intent().apply {
            spec.action?.let { action = it }
            if (!spec.componentPackage.isNullOrBlank() && !spec.componentClass.isNullOrBlank()) {
                component = ComponentName(spec.componentPackage, spec.componentClass)
            }
            spec.dataUri?.let { raw ->
                data = if (raw.startsWith("package:")) {
                    Uri.fromParts("package", raw.removePrefix("package:"), null)
                } else {
                    Uri.parse(raw)
                }
            }
            for (category in spec.categories) {
                addCategory(category)
            }
            for ((k, v) in spec.stringExtras) {
                putExtra(k, v)
            }
            spec.highlightKey?.takeIf { it.isNotBlank() }?.let { key ->
                putExtra(EXTRA_SETTINGS_FRAGMENT_ARG_KEY, key)
                putExtra(
                    EXTRA_SETTINGS_SHOW_FRAGMENT_ARGS,
                    Bundle().apply { putString(EXTRA_SETTINGS_FRAGMENT_ARG_KEY, key) },
                )
            }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /**
     * Attempts to launch the first per-app OEM settings screen directly via startActivity()
     * (avoiding PackageManager.resolveActivity false-negatives under targetSdk 35 package visibility),
     * falling back straight to Fy1OTP's own App Details page instead of any global all-app list.
     * Returns true when a dedicated OEM per-app page opened directly, false when App Details opened.
     */
    fun openOemSettingsOrAppDetails(
        context: Context,
        targets: List<OemComponentTarget>,
    ): Boolean {
        val oemSpecs = targets.map { buildOemTargetIntentSpec(it, context.packageName) }
        val openedDirect = tryLaunchSpecs(oemSpecs) { spec ->
            context.startActivity(toAndroidIntent(spec))
        }
        if (openedDirect) {
            return true
        }

        openAppDetailsSettings(context)
        return false
    }

    fun openAppDetailsSettings(context: Context): Boolean {
        return tryLaunchSpecs(listOf(buildAppDetailsIntentSpec(context.packageName))) { spec ->
            context.startActivity(toAndroidIntent(spec))
        }
    }

    @SuppressLint("BatteryLife")
    fun openBatteryOptimizationSettings(context: Context): Boolean {
        val specs = buildBatteryOptimizationIntentSpecs(context.packageName)
        return tryLaunchSpecs(specs) { spec ->
            context.startActivity(toAndroidIntent(spec))
        }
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
        val listenerClassName =
            com.fy1ng.fy1otp.service.SmsNotificationListenerService::class.java.name
        val specs = buildNotificationListenerIntentSpecs(
            packageName = context.packageName,
            listenerClassName = listenerClassName,
        )
        return tryLaunchSpecs(specs) { spec ->
            context.startActivity(toAndroidIntent(spec))
        }
    }

    /**
     * Safely attempts to open Android's Enhanced Notifications / Notification Assistant settings page,
     * falling back cleanly to Notification Listener or App Notification settings if OEM ROM removed it.
     */
    fun openEnhancedNotificationsOrSettings(context: Context): Boolean {
        val directSpecs = listOf(
            LaunchIntentSpec(action = "android.settings.NOTIFICATION_ASSISTANT_SETTINGS"),
            LaunchIntentSpec(
                componentPackage = "com.android.settings",
                componentClass = "com.android.settings.Settings\$NotificationAssistantSettingsActivity",
            ),
            LaunchIntentSpec(
                componentPackage = "com.android.settings",
                componentClass = "com.android.settings.notification.ConfigureNotificationSettings",
            ),
        )
        if (tryLaunchSpecs(directSpecs) { spec -> context.startActivity(toAndroidIntent(spec)) }) {
            return true
        }
        openNotificationListenerSettings(context)
        return false
    }

    /**
     * Pure Intent spec chain for Android 16+ Promoted Notifications ("Live Updates") settings:
     * 1. Platform Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS (API 36+)
     * 2. Alternative OEM/preview action "android.settings.MANAGE_APP_PROMOTED_NOTIFICATIONS"
     * 3. Standard Settings.ACTION_APP_NOTIFICATION_SETTINGS fallback
     */
    fun buildPromotedNotificationIntentSpecs(packageName: String): List<LaunchIntentSpec> {
        return listOf(
            LaunchIntentSpec(
                action = Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS,
                stringExtras = mapOf(Settings.EXTRA_APP_PACKAGE to packageName),
            ),
            LaunchIntentSpec(
                action = ACTION_MANAGE_APP_PROMOTED_NOTIFICATIONS,
                dataUri = "package:$packageName",
                stringExtras = mapOf(Settings.EXTRA_APP_PACKAGE to packageName),
            ),
            LaunchIntentSpec(
                action = Settings.ACTION_APP_NOTIFICATION_SETTINGS,
                stringExtras = mapOf(Settings.EXTRA_APP_PACKAGE to packageName),
            ),
        )
    }

    /**
     * Pure Intent spec chain for SYSTEM_ALERT_WINDOW ("Display over other apps") permission:
     * 1. Settings.ACTION_MANAGE_OVERLAY_PERMISSION scoped to Fy1OTP package URI
     * 2. App Details fallback
     */
    fun buildOverlayPermissionIntentSpecs(packageName: String): List<LaunchIntentSpec> {
        return listOf(
            LaunchIntentSpec(
                action = Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                dataUri = "package:$packageName",
            ),
            buildAppDetailsIntentSpec(packageName),
        )
    }

    fun openPromotedNotificationSettings(context: Context): Boolean {
        val specs = buildPromotedNotificationIntentSpecs(context.packageName)
        if (tryLaunchSpecs(specs) { spec -> context.startActivity(toAndroidIntent(spec)) }) {
            return true
        }
        return openAppDetailsSettings(context)
    }

    fun openOverlayPermissionSettings(context: Context): Boolean {
        val specs = buildOverlayPermissionIntentSpecs(context.packageName)
        return tryLaunchSpecs(specs) { spec ->
            context.startActivity(toAndroidIntent(spec))
        }
    }

    /**
     * Pure Intent spec chain to jump directly to a single NotificationChannel settings page
     * (e.g. hiding the persistent keep-alive FGS channel while keeping OTP alert notifications active):
     * 1. Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS (EXTRA_APP_PACKAGE + EXTRA_CHANNEL_ID)
     * 2. Settings.ACTION_APP_NOTIFICATION_SETTINGS (EXTRA_APP_PACKAGE)
     * 3. App Details fallback
     */
    fun buildNotificationChannelIntentSpecs(
        packageName: String,
        channelId: String,
    ): List<LaunchIntentSpec> {
        return listOf(
            LaunchIntentSpec(
                action = Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS,
                stringExtras = mapOf(
                    Settings.EXTRA_APP_PACKAGE to packageName,
                    Settings.EXTRA_CHANNEL_ID to channelId,
                ),
            ),
            LaunchIntentSpec(
                action = Settings.ACTION_APP_NOTIFICATION_SETTINGS,
                stringExtras = mapOf(Settings.EXTRA_APP_PACKAGE to packageName),
            ),
            buildAppDetailsIntentSpec(packageName),
        )
    }

    fun openNotificationChannelSettings(context: Context, channelId: String): Boolean {
        val specs = buildNotificationChannelIntentSpecs(context.packageName, channelId)
        return tryLaunchSpecs(specs) { spec ->
            context.startActivity(toAndroidIntent(spec))
        }
    }

    internal fun isChannelImportanceHidden(importance: Int?): Boolean {
        return importance == NotificationManager.IMPORTANCE_NONE
    }

    /**
     * Returns true ONLY when the given notification channel exists and has been explicitly
     * disabled by the user (IMPORTANCE_NONE). Safely returns false if the channel has not
     * been created yet or if querying NotificationManager throws.
     */
    fun isNotificationChannelHidden(context: Context, channelId: String): Boolean {
        if (channelId.isBlank()) return false
        return try {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return false
            isChannelImportanceHidden(nm.getNotificationChannel(channelId)?.importance)
        } catch (_: Throwable) {
            false
        }
    }
}
