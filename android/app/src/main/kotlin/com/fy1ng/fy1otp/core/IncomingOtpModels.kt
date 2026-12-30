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

enum class LocalImapAuthType {
    PASSWORD,
    OAUTH_MICROSOFT,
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
    val authType: LocalImapAuthType = LocalImapAuthType.PASSWORD,
    val password: String = "",
    val oauthClientId: String = "",
    val oauthAccessToken: String = "",
    val oauthRefreshToken: String = "",
    val oauthTokenExpiresAtMs: Long = 0L,
    val mailbox: String = "INBOX",
    val monitorSpam: Boolean = false,
    val sendImapId: Boolean = false,
    val markReadOnCopy: Boolean = false,
    val enabled: Boolean = true,
) {
    val isOAuthMicrosoft: Boolean
        get() = authType == LocalImapAuthType.OAUTH_MICROSOFT

    val hasOAuthCredentials: Boolean
        get() = oauthRefreshToken.isNotBlank() || oauthAccessToken.isNotBlank()

    override fun toString(): String =
        "LocalImapAccountConfig(id=$id, version=$version, name=$name, provider=$provider, " +
            "email=$email, imapHost=$imapHost, imapPort=$imapPort, useTls=$useTls, " +
            "authType=$authType, password=***, oauthClientId=${oauthClientId.ifBlank { "default" }}, " +
            "oauthAccessToken=***, oauthRefreshToken=***, oauthTokenExpiresAtMs=$oauthTokenExpiresAtMs, " +
            "mailbox=$mailbox, monitorSpam=$monitorSpam, sendImapId=$sendImapId, " +
            "markReadOnCopy=$markReadOnCopy, enabled=$enabled)"
}

data class LocalImapAccountStatus(
    val accountId: String,
    val state: ImapWorkerState,
    val mode: String = "",
    val lastError: String = "",
    val lastSyncWallMs: Long? = null,
)
