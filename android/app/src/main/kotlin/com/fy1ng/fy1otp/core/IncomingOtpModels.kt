package com.fy1ng.fy1otp.core

enum class IncomingOtpSource {
    SERVER_WS,
    LOCAL_IMAP,
}

enum class LocalImapCoexistenceMode {
    AUTO_PAUSE_WHEN_SERVER_CONNECTED,
    ALWAYS_LOCAL,
    SERVER_ONLY,
}

enum class ImapWorkerState {
    DISABLED,
    PAUSED_BY_SERVER,
    CONNECTING,
    IDLE,
    POLLING,
    RECONNECTING,
    AUTH_ERROR,
}

data class LocalImapMailRef(
    val accountId: String,
    val accountVersion: Long,
    val mailbox: String,
    val uidValidity: Long,
    val uid: Long,
    val autoMarkEligible: Boolean,
)

data class IncomingOtp(
    val id: String,
    val code: String,
    val channel: String,
    val issuer: String,
    val sourceLabel: String,
    val sender: String,
    val snippet: String,
    val simulated: Boolean,
    val fromSpam: Boolean,
    val sourceDeviceId: String,
    val source: IncomingOtpSource,
    val receivedAtWallMs: Long,
    val expiresAtWallMs: Long,
    val expiresAtElapsedMs: Long,
    val localImapRef: LocalImapMailRef? = null,
) {
    override fun toString(): String =
        "IncomingOtp(id=$id, channel=$channel, issuer=$issuer, sourceLabel=$sourceLabel, " +
            "simulated=$simulated, fromSpam=$fromSpam, sourceDeviceId=$sourceDeviceId, " +
            "source=$source, receivedAtWallMs=$receivedAtWallMs, expiresAtWallMs=$expiresAtWallMs, " +
            "expiresAtElapsedMs=$expiresAtElapsedMs, localImapRef=$localImapRef)"
}

enum class ServerSyncConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    AUTH_ERROR,
}

data class LocalImapAccountConfig(
    val id: String,
    val version: Long = 1L,
    val name: String,
    val provider: String,
    val email: String,
    val imapHost: String,
    val imapPort: Int = 993,
    val useTls: Boolean = true,
    val password: String = "",
    val mailbox: String = "INBOX",
    val monitorSpam: Boolean = false,
    val sendImapId: Boolean = false,
    val markReadOnCopy: Boolean = false,
    val enabled: Boolean = true,
) {
    override fun toString(): String =
        "LocalImapAccountConfig(id=$id, version=$version, name=$name, provider=$provider, " +
            "email=$email, imapHost=$imapHost, imapPort=$imapPort, useTls=$useTls, " +
            "password=***, mailbox=$mailbox, monitorSpam=$monitorSpam, sendImapId=$sendImapId, " +
            "markReadOnCopy=$markReadOnCopy, enabled=$enabled)"
}

data class LocalImapAccountStatus(
    val accountId: String,
    val state: ImapWorkerState,
    val mode: String = "",
    val lastError: String = "",
    val lastSyncWallMs: Long? = null,
)
