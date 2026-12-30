package com.fy1ng.fy1otp.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.fy1ng.fy1otp.Fy1OtpApp
import com.fy1ng.fy1otp.core.AppPreferences
import com.fy1ng.fy1otp.core.LocalImapCoexistenceMode
import com.fy1ng.fy1otp.core.RuntimeLifecyclePolicy

internal fun shouldStartRuntimeOnBoot(
    action: String?,
    prefs: AppPreferences,
    hasValidServerCred: Boolean,
    hasEnabledLocalImap: Boolean,
    hasAnyCapturePermission: Boolean,
): Boolean {
    if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
        return false
    }
    val allowByBootPref = action == Intent.ACTION_MY_PACKAGE_REPLACED || prefs.autoStartOnBoot
    if (!allowByBootPref) return false

    val policyWantsFgs = RuntimeLifecyclePolicy.shouldKeepForegroundServiceAlive(
        prefs = prefs,
        hasValidServerCred = hasValidServerCred,
        hasEnabledLocalImap = hasEnabledLocalImap,
    )
    if (!policyWantsFgs) return false

    val activeReverseWs = RuntimeLifecyclePolicy.shouldRunReverseWs(prefs, hasValidServerCred)
    val activeLocalImap = hasEnabledLocalImap &&
        prefs.localImapCoexistenceMode != LocalImapCoexistenceMode.SERVER_ONLY
    if (activeReverseWs || activeLocalImap) {
        // Reverse push and standalone local IMAP do NOT require SMS capture permissions.
        return true
    }
    return hasAnyCapturePermission
}

/**
 * Resumes foreground runtime (SMS forwarding, reverse WS push, and/or standalone local IMAP)
 * after device reboot or APK update when `autoStartOnBoot` is enabled.
 */
class BootCompletedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        if (context == null || intent == null) return
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }
        if (!Fy1OtpApp.isUserUnlocked(context)) return

        val container = Fy1OtpApp.containerOrNull(context) ?: return
        val prefs = container.credentialStore.preferences.value
        val hasValidServer = container.hasValidServerCredentials()
        val hasEnabledLocalImap = container.hasEnabledLocalImapAccounts()
        val shouldStart = shouldStartRuntimeOnBoot(
            action = action,
            prefs = prefs,
            hasValidServerCred = hasValidServer,
            hasEnabledLocalImap = hasEnabledLocalImap,
            hasAnyCapturePermission = Fy1OtpApp.hasAnyActiveCapturePermission(context, prefs),
        )

        if (shouldStart) {
            Fy1OtpApp.syncMonitoringRuntime(context)
        } else {
            Fy1OtpApp.syncReceiverComponentState(context, enabled = false)
        }
    }
}
