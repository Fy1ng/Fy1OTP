package com.fy1ng.fy1otp.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.fy1ng.fy1otp.R
import com.fy1ng.fy1otp.imap.ImapProviderPresets

/**
 * Official uniform 1:1 mail service logos for all 14 canonical Fy1OTP providers,
 * matching `web/src/components/ProviderLogos.tsx` 1:1.
 */
@Composable
fun ProviderBrandIcon(
    providerId: String,
    size: Dp = 32.dp,
    modifier: Modifier = Modifier,
) {
    val canonical = ImapProviderPresets.normalizeProviderId(providerId)
    val resId = providerLogoDrawableRes(canonical)
    Image(
        painter = painterResource(id = resId),
        contentDescription = null,
        contentScale = ContentScale.Fit,
        modifier = modifier.size(size),
    )
}

@DrawableRes
internal fun providerLogoDrawableRes(providerId: String): Int =
    when (ImapProviderPresets.normalizeProviderId(providerId)) {
        ImapProviderPresets.QQ.id -> R.drawable.ic_provider_qq
        ImapProviderPresets.NETEASE_163.id -> R.drawable.ic_provider_163
        ImapProviderPresets.GMAIL.id -> R.drawable.ic_provider_gmail
        ImapProviderPresets.OUTLOOK.id -> R.drawable.ic_provider_outlook
        ImapProviderPresets.ICLOUD.id -> R.drawable.ic_provider_icloud
        ImapProviderPresets.YAHOO.id -> R.drawable.ic_provider_yahoo
        ImapProviderPresets.M365_EDU.id -> R.drawable.ic_provider_m365_edu
        ImapProviderPresets.ALIYUN.id -> R.drawable.ic_provider_aliyun
        ImapProviderPresets.EXMAIL_QQ.id -> R.drawable.ic_provider_exmail_qq
        ImapProviderPresets.QIYE_163.id -> R.drawable.ic_provider_qiye_163
        ImapProviderPresets.FEISHU.id -> R.drawable.ic_provider_feishu
        ImapProviderPresets.SINA.id -> R.drawable.ic_provider_sina
        ImapProviderPresets.CARRIER.id -> R.drawable.ic_provider_carrier
        else -> R.drawable.ic_provider_custom
    }
