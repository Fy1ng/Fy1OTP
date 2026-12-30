package com.fy1ng.fy1otp.core

/**
 * Pure, side-effect-free runtime policy predicates decoupling SMS forwarding,
 * reverse WebSocket push, foreground service keep-alive, and standalone local IMAP.
 */
object RuntimeLifecyclePolicy {

    fun shouldKeepForegroundServiceAlive(
        prefs: AppPreferences,
        hasValidServerCred: Boolean,
        hasEnabledLocalImap: Boolean,
    ): Boolean {
        val needForServer = hasValidServerCred && (prefs.monitoringEnabled || prefs.reversePushEnabled)
        val needForLocalImap = hasEnabledLocalImap &&
            prefs.localImapCoexistenceMode != LocalImapCoexistenceMode.SERVER_ONLY
        return needForServer || needForLocalImap
    }

    fun shouldSendSmsHeartbeat(
        prefs: AppPreferences,
        hasValidServerCred: Boolean,
    ): Boolean {
        return hasValidServerCred && prefs.monitoringEnabled
    }

    fun shouldRunReverseWs(
        prefs: AppPreferences,
        hasValidServerCred: Boolean,
    ): Boolean {
        return hasValidServerCred && prefs.reversePushEnabled
    }
}
