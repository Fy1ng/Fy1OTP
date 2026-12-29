package com.fy1ng.fy1otp.core

import android.os.Build

data class RomTroubleshootingGuide(
    val brandTitle: String,
    val tips: List<String>,
)

/**
 * Optional, honest troubleshooting guidance for Android 13+ Restricted Settings
 * and Chinese OEM verification-code broadcast restrictions.
 * Never treated as a mandatory prerequisite when standard SMS broadcasts already work.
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

        val brandPair: Pair<String, List<String>> = when {
            tag.contains("xiaomi") || tag.contains("redmi") || tag.contains("poco") -> {
                "小米 / Redmi (HyperOS · MIUI)" to listOf(
                    "若普通测试正常但收不到运营商验证码: 进入系统「应用详情 -> 权限管理」, 额外允许「通知类短信」权限.",
                    "如仍被系统拦截, 可在系统「短信 -> 设置」中检查「验证码安全保护」与「5G 消息」开关, 并将本应用设为自启动与省电无限制."
                )
            }
            tag.contains("vivo") || tag.contains("iqoo") -> {
                "vivo / iQOO (OriginOS)" to listOf(
                    "若收不到验证码短信广播: 打开系统「信息 -> 设置 -> 隐私保护」, 检查是否开启了「验证码安全保护」拦截第三方广播.",
                    "锁屏保活建议: 在「应用详情 -> 电量」中选择「允许后台高耗电」, 并在权限设置中允许自启动."
                )
            }
            tag.contains("oppo") || tag.contains("oneplus") || tag.contains("realme") -> {
                "OPPO / 一加 / 真我 (ColorOS)" to listOf(
                    "若收不到验证码短信广播: 打开系统「信息 -> 右上角菜单 -> 设置 -> 隐私保护」, 检查「验证码安全保护」开关.",
                    "锁屏保活建议: 在「应用详情 -> 耗电管理」中开启「允许完全后台行为」与「允许应用自启动」."
                )
            }
            tag.contains("huawei") || tag.contains("honor") -> {
                "华为 / 荣耀 (MagicOS · 鸿蒙)" to listOf(
                    "若收不到验证码短信广播: 打开系统「信息 -> 更多 -> 设置 -> 高级」, 检查「验证码安全保护」开关.",
                    "锁屏保活建议: 在「系统设置 -> 应用启动管理」中将 Fy1OTP 改为手动管理 (允许自启动与后台活动)."
                )
            }
            else -> {
                "通用 Android 系统" to listOf(
                    "建议点击上方「忽略电池优化」将应用加入省电白名单, 防止息屏后网络连接被系统挂起.",
                    "若个别运营商开启了增强版 RCS / 5G 富媒体消息导致传统短信广播未触发, 可在系统短信设置中切回普通短信接收."
                )
            }
        }

        val combinedTips = buildList {
            if (restrictedTip != null) add(restrictedTip)
            addAll(brandPair.second)
        }
        return RomTroubleshootingGuide(
            brandTitle = brandPair.first,
            tips = combinedTips,
        )
    }
}
