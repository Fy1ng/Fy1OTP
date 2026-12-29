package com.fy1ng.fy1otp.core

import android.os.Build

data class RomTroubleshootingGuide(
    val brandTitle: String,
    val recentsLockHint: String,
    val backgroundPowerHint: String,
    val smsTips: List<String>,
)

/**
 * Device-aware background keep-alive (including Recents task locking) and SMS broadcast
 * troubleshooting guidance for Android 13+ Restricted Settings and OEM verification protections.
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

        val rcsTip = "若运营商通过「5G 消息 / RCS」下发验证码, 系统不会触发普通短信广播; 可在系统「信息 -> 设置」中关闭「5G 消息 / RCS」降级为普通短信."

        val guide = when {
            tag.contains("xiaomi") || tag.contains("redmi") || tag.contains("poco") -> {
                RomTroubleshootingGuide(
                    brandTitle = "小米 / Redmi (HyperOS · MIUI)",
                    recentsLockHint = "上滑进入多任务(最近任务)界面, 长按 Fy1OTP 卡片并点击「锁形图标」后台加锁, 防止一键清理结束进程.",
                    backgroundPowerHint = "打开「应用详情 -> 省电策略」选择「无限制」, 并开启「自启动」权限.",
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
                    recentsLockHint = "上滑悬停进入多任务(最近任务)界面, 下拉 Fy1OTP 卡片(或点击卡片右上角菜单选择「锁定」)完成后台加锁, 防止一键清理杀后台.",
                    backgroundPowerHint = "打开「应用详情 -> 电量」选择「允许后台高耗电」, 并在「权限 -> 自启动」中允许自启动.",
                    smsTips = listOf(
                        "若部分验证码(尤其是银行/支付/账单类)收不到且未出现在动态中: 打开系统「信息 -> 设置 -> 隐私保护」, 关闭「验证码安全保护」和「财务信息保护」开关.",
                        "如仍拦截部分平台短信, 可在系统「信息 -> 设置」中检查「骚扰拦截规则」及「信息服务 -> 智慧信息服务」.",
                        rcsTip,
                    ),
                )
            }
            tag.contains("oppo") || tag.contains("oneplus") || tag.contains("realme") -> {
                RomTroubleshootingGuide(
                    brandTitle = "OPPO / 一加 / 真我 (ColorOS)",
                    recentsLockHint = "进入多任务(最近任务)界面, 点击 Fy1OTP 卡片右上角菜单选择「锁定」完成后台加锁, 防止一键清理杀后台.",
                    backgroundPowerHint = "打开「应用详情 -> 耗电管理」, 开启「允许完全后台行为」与「允许应用自启动」.",
                    smsTips = listOf(
                        "若部分验证码收不到且未出现在动态中: 打开系统「信息 -> 右上角菜单 -> 设置 -> 隐私保护」, 关闭「验证码安全保护」开关.",
                        rcsTip,
                    ),
                )
            }
            tag.contains("huawei") || tag.contains("honor") -> {
                RomTroubleshootingGuide(
                    brandTitle = "华为 / 荣耀 (MagicOS · 鸿蒙)",
                    recentsLockHint = "进入多任务(最近任务)界面, 下拉 Fy1OTP 卡片出现锁形图标即完成后台加锁, 防止一键清理误杀.",
                    backgroundPowerHint = "在「系统设置 -> 应用启动管理」中将 Fy1OTP 改为手动管理, 勾选「允许自启动」与「允许后台活动」.",
                    smsTips = listOf(
                        "若部分验证码收不到且未出现在动态中: 打开系统「信息 -> 更多 -> 设置 -> 高级」, 关闭「验证码安全保护」开关.",
                        rcsTip,
                    ),
                )
            }
            else -> {
                RomTroubleshootingGuide(
                    brandTitle = "通用 Android 系统",
                    recentsLockHint = "进入多任务(最近任务)界面将 Fy1OTP 卡片锁定/固定在后台, 避免一键清理时被系统结束进程.",
                    backgroundPowerHint = "点击下方「忽略电池优化」将应用加入省电白名单, 防止息屏后网络连接与服务被系统挂起.",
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
}
