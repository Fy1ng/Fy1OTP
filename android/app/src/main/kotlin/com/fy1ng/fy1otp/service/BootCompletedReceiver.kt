package com.fy1ng.fy1otp.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.fy1ng.fy1otp.Fy1OtpApp

/**
 * Resumes foreground SMS OTP listener after device reboot or APK update
 * when user enabled both monitoring and autoStartOnBoot.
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
        val hasServer = container.credentialStore.credentials.value != null &&
            container.credentialStore.keystoreError.value == null
        val shouldStart = prefs.monitoringEnabled &&
            (action == Intent.ACTION_MY_PACKAGE_REPLACED || prefs.autoStartOnBoot) &&
            hasServer &&
            Fy1OtpApp.hasAnyActiveCapturePermission(context, prefs)

        Fy1OtpApp.syncMonitoringRuntime(context, wantActive = shouldStart)
    }
}
