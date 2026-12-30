package com.fy1ng.fy1otp

import com.fy1ng.fy1otp.core.AccountSyncClaimOutcome
import com.fy1ng.fy1otp.core.ClaimOutcome
import com.fy1ng.fy1otp.core.EnvelopeCipher
import com.fy1ng.fy1otp.core.Fy1OtpApiClient
import com.fy1ng.fy1otp.core.LocalImapAccountConfig
import com.fy1ng.fy1otp.core.LocalImapAuthType
import com.fy1ng.fy1otp.imap.ACCOUNT_SYNC_AAD_PREFIX
import com.fy1ng.fy1otp.imap.AccountSyncCommitOp
import com.fy1ng.fy1otp.imap.AccountSyncCommitResult
import com.fy1ng.fy1otp.imap.AccountSyncDecision
import com.fy1ng.fy1otp.imap.AccountSyncMatchKind
import com.fy1ng.fy1otp.imap.AccountSyncPlanner
import com.fy1ng.fy1otp.imap.AccountSyncProtocol
import com.fy1ng.fy1otp.imap.LocalImapAccountStore
import com.fy1ng.fy1otp.imap.LocalImapStorageBackend
import com.fy1ng.fy1otp.imap.MicrosoftOAuthClient
import com.fy1ng.fy1otp.imap.SyncedEmailAccountItem
import com.fy1ng.fy1otp.ui.LocalImapEditorState
import com.fy1ng.fy1otp.ui.MicrosoftOAuthFlowUiState
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private class CountingImapBackend(
    @Volatile var bytes: ByteArray? = null,
    @Volatile var failNextWrite: Boolean = false,
) : LocalImapStorageBackend {
    val writeCount = AtomicInteger(0)

    override fun readEncryptedFile(): ByteArray? = bytes?.clone()

    override fun writeEncryptedFileAtomically(bytes: ByteArray) {
        if (failNextWrite) {
            throw IOException("simulated disk write failure")
        }
        writeCount.incrementAndGet()
        this.bytes = bytes.clone()
    }

    override fun deleteEncryptedFile() {
        bytes = null
    }
}

private class SyncTestGcmCipher : EnvelopeCipher {
    private val key: SecretKey = KeyGenerator.getInstance("AES").apply {
        init(256, SecureRandom())
    }.generateKey()

    override fun encrypt(plaintext: ByteArray): Pair<ByteArray, ByteArray> {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key)
        return c.iv to c.doFinal(plaintext)
    }

    override fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        return c.doFinal(ciphertext)
    }
}

class AccountSyncTest {

    @Test
    fun endToEndQrClaimAes256GcmDecryptionCrossQrGuardAndTimeout() = runBlocking {
        val syncId = "sync_test1234"
        val claimToken = "a".repeat(64)
        val rawKey = ByteArray(32) { (it + 7).toByte() }
        val rawNonce = ByteArray(12) { (it + 3).toByte() }
        val plainBundleJson = """
            {
              "v": 1,
              "exportedAt": "2026-12-30T12:00:00Z",
              "accounts": [
                {
                  "sourceAccountId": "pc-1",
                  "provider": "qq",
                  "name": "QQ 主邮",
                  "email": "alice@qq.com",
                  "imapHost": "imap.qq.com",
                  "imapPort": 993,
                  "useTls": true,
                  "authType": "password",
                  "password": "qq-auth-code-16",
                  "mailbox": "INBOX",
                  "sendImapId": false,
                  "markReadOnCopy": true,
                  "enabled": true
                },
                {
                  "sourceAccountId": "pc-2",
                  "provider": "outlook",
                  "name": "Outlook 个人",
                  "email": "alice@outlook.com",
                  "imapHost": "outlook.office365.com",
                  "imapPort": 993,
                  "useTls": true,
                  "authType": "oauth_microsoft",
                  "oauthClientId": "",
                  "mailbox": "INBOX",
                  "sendImapId": false,
                  "markReadOnCopy": false,
                  "enabled": true
                }
              ]
            }
        """.trimIndent()

        val encCipher = Cipher.getInstance("AES/GCM/NoPadding")
        encCipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(rawKey, "AES"), GCMParameterSpec(128, rawNonce))
        encCipher.updateAAD((ACCOUNT_SYNC_AAD_PREFIX + syncId).encodeToByteArray())
        val ctBytes = encCipher.doFinal(plainBundleJson.encodeToByteArray())

        val keyB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(rawKey)
        val nonceB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(rawNonce)
        val ctB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(ctBytes)

        val claimCalls = AtomicInteger(0)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/api/v1/health" -> MockResponse().setResponseCode(200)
                        .setBody("""{"service":"fy1otp","status":"ok","version":"0.1.0","authRequired":false}""")

                    "/api/v1/accounts/sync/claim" -> {
                        val n = claimCalls.incrementAndGet()
                        if (n == 1) {
                            MockResponse().setResponseCode(200).setBody(
                                """{"v":1,"syncId":"$syncId","alg":"A256GCM","nonce":"$nonceB64","ciphertext":"$ctB64"}"""
                            )
                        } else {
                            MockResponse().setResponseCode(401).setBody("""{"error":"already consumed"}""")
                        }
                    }

                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()

        try {
            val origin = server.url("/").toString().trimEnd('/')
            val qrJson = """{"v":1,"kind":"account_sync","syncId":"$syncId","endpoints":["$origin"],"claimToken":"$claimToken","key":"$keyB64"}"""
            val api = Fy1OtpApiClient()

            // 1. Happy path claim + AES-GCM decrypt
            val out = api.claimAccountSyncFromQrJson(qrJson, "dev-1", "vivo X200")
            assertTrue("Expected Success, got $out", out is AccountSyncClaimOutcome.Success)
            val bundle = (out as AccountSyncClaimOutcome.Success).bundle
            assertEquals(2, bundle.accounts.size)
            assertEquals("qq-auth-code-16", bundle.accounts[0].password)
            assertEquals("oauth_microsoft", bundle.accounts[1].authType)
            assertFalse("SyncedEmailAccountItem.toString must redact password", bundle.accounts[0].toString().contains("qq-auth-code-16"))

            // 2. Cross-QR guard: scanning sync QR in pairing flow & pairing QR in sync flow
            val wrongPair = api.pairFromQrJson(qrJson, "dev-1", "vivo X200")
            assertTrue(wrongPair is ClaimOutcome.Rejected)
            assertTrue((wrongPair as ClaimOutcome.Rejected).message.contains("邮箱同步码"))

            val pairingQr = """{"v":1,"endpoints":["$origin"],"pairingToken":"tok123","authRequired":false}"""
            val wrongSync = api.claimAccountSyncFromQrJson(pairingQr, "dev-1", "vivo X200")
            assertTrue(wrongSync is AccountSyncClaimOutcome.Rejected)
            assertTrue((wrongSync as AccountSyncClaimOutcome.Rejected).message.contains("服务端配对码"))

            // 3. Tampered AAD (wrong syncId) fails decryption cleanly
            val badDecrypt = AccountSyncProtocol.decryptBundle("sync_wrong", keyB64, nonceB64, ctB64)
            assertTrue("Tampered AAD must fail GCM tag verification", badDecrypt.isFailure)

            // 4. Read timeout returns UncertainTimeout without automatic replay
            val slowServer = MockWebServer()
            val slowClaimCalls = AtomicInteger(0)
            slowServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    return if (request.path == "/api/v1/health") {
                        MockResponse().setResponseCode(200)
                            .setBody("""{"service":"fy1otp","status":"ok","version":"0.1.0","authRequired":false}""")
                    } else {
                        slowClaimCalls.incrementAndGet()
                        MockResponse().setHeadersDelay(600, TimeUnit.MILLISECONDS).setResponseCode(200).setBody("{}")
                    }
                }
            }
            slowServer.start()
            try {
                val slowOrigin = slowServer.url("/").toString().trimEnd('/')
                val slowQr = """{"v":1,"kind":"account_sync","syncId":"$syncId","endpoints":["$slowOrigin"],"claimToken":"$claimToken","key":"$keyB64"}"""
                val tightClient = OkHttpClient.Builder()
                    .connectTimeout(1_000, TimeUnit.MILLISECONDS)
                    .readTimeout(150, TimeUnit.MILLISECONDS)
                    .callTimeout(300, TimeUnit.MILLISECONDS)
                    .build()
                val slowApi = Fy1OtpApiClient(baseClient = tightClient)
                val timeoutOut = slowApi.claimAccountSyncFromQrJson(slowQr, "dev-1", "vivo X200")
                assertTrue("Expected UncertainTimeout, got $timeoutOut", timeoutOut is AccountSyncClaimOutcome.UncertainTimeout)
                assertEquals("OneShot claim must never be replayed on timeout", 1, slowClaimCalls.get())
            } finally {
                slowServer.shutdown()
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun batchImportIsAtomicFailsClosedOnKeystoreErrorAndGuardsStaleTargets() {
        val cipher = SyncTestGcmCipher()
        val backend = CountingImapBackend()
        val store = LocalImapAccountStore(backend, cipher)

        // Seed 2 existing accounts with same email + provider + DIFFERENT mailboxes (B2!)
        val inboxAcc = store.upsertAccount(
            LocalImapAccountConfig(
                id = "phone-qq-inbox",
                name = "QQ 收件箱",
                provider = "qq",
                email = "same@qq.com",
                imapHost = "imap.qq.com",
                imapPort = 993,
                password = "old-inbox-password",
                mailbox = "INBOX",
            )
        ).getOrThrow()
        val archiveAcc = store.upsertAccount(
            LocalImapAccountConfig(
                id = "phone-qq-archive",
                name = "QQ 归档",
                provider = "qq",
                email = "same@qq.com",
                imapHost = "imap.qq.com",
                imapPort = 993,
                password = "old-archive-password",
                mailbox = "Archive",
            )
        ).getOrThrow()
        assertEquals(2, backend.writeCount.get())

        // 1. B2: Exact mailbox match resolves uniquely; unmatched mailbox with 2 same-email candidates is AMBIGUOUS (SKIP)!
        val incoming = listOf(
            SyncedEmailAccountItem(
                provider = "qq",
                name = "PC QQ INBOX",
                email = "same@qq.com",
                imapHost = "imap.qq.com",
                imapPort = 993,
                authType = "password",
                password = "new-inbox-password",
                mailbox = "INBOX",
            ),
            SyncedEmailAccountItem(
                provider = "qq",
                name = "PC QQ Other",
                email = "same@qq.com",
                imapHost = "imap.qq.com",
                imapPort = 993,
                authType = "password",
                password = "other-password",
                mailbox = "Work",
            ),
            SyncedEmailAccountItem(
                provider = "gmail",
                name = "Gmail OAuth",
                email = "g@gmail.com",
                imapHost = "imap.gmail.com",
                imapPort = 993,
                authType = "oauth_google",
            ),
            SyncedEmailAccountItem(
                provider = "163",
                name = "网易新邮",
                email = "new@163.com",
                imapHost = "imap.163.com",
                imapPort = 993,
                authType = "password",
                password = "163-auth-code",
                mailbox = "INBOX",
            ),
        )

        val planned = AccountSyncPlanner.plan(incoming, store.accounts.value)
        assertEquals(AccountSyncMatchKind.CONFLICT_SINGLE, planned[0].matchKind)
        assertEquals(inboxAcc.id, planned[0].selectedTargetId)
        assertEquals(AccountSyncDecision.SKIP, planned[0].decision) // safe default!

        assertEquals(AccountSyncMatchKind.CONFLICT_AMBIGUOUS, planned[1].matchKind)
        assertEquals(AccountSyncDecision.SKIP, planned[1].decision)
        assertEquals(2, planned[1].candidateTargets.size)

        assertEquals(AccountSyncMatchKind.UNSUPPORTED_GOOGLE_OAUTH, planned[2].matchKind)
        assertEquals(AccountSyncDecision.SKIP, planned[2].decision)

        assertEquals(AccountSyncMatchKind.NEW, planned[3].matchKind)
        assertEquals(AccountSyncDecision.IMPORT_NEW, planned[3].decision)

        // B1: Switching a single conflict to IMPORT_NEW and then using batch toggle MUST restore targetId
        // (both batch SKIP -> 0 ops, and batch OVERWRITE -> overwrites original inboxAcc.id, never duplicates!)
        val switchedToCopy = planned.mapIndexed { idx, e ->
            if (idx == 0) e.copy(decision = AccountSyncDecision.IMPORT_NEW, selectedTargetId = null) else e
        }
        val batchSkip = AccountSyncPlanner.applyBatchConflictPolicy(switchedToCopy, overwriteSingleConflicts = false)
        assertEquals(AccountSyncDecision.SKIP, batchSkip[0].decision)
        assertEquals(inboxAcc.id, batchSkip[0].selectedTargetId)
        val skipOps = AccountSyncPlanner.buildCommitOperations(
            batchSkip.mapIndexed { idx, e -> if (idx == 3) e.copy(decision = AccountSyncDecision.SKIP) else e }
        ).getOrThrow()
        assertTrue("Batch SKIP after IMPORT_NEW must emit ZERO write operations", skipOps.isEmpty())

        val batchOverwriteAfterCopy = AccountSyncPlanner.applyBatchConflictPolicy(switchedToCopy, overwriteSingleConflicts = true)
        assertEquals(AccountSyncDecision.OVERWRITE_EXISTING, batchOverwriteAfterCopy[0].decision)
        assertEquals(inboxAcc.id, batchOverwriteAfterCopy[0].selectedTargetId)
        val overwriteOps = AccountSyncPlanner.buildCommitOperations(batchOverwriteAfterCopy).getOrThrow()
        assertTrue(
            "Batch OVERWRITE after IMPORT_NEW must overwrite original inboxAcc.id, not add duplicate",
            overwriteOps[0] is AccountSyncCommitOp.OverwriteExisting &&
                (overwriteOps[0] as AccountSyncCommitOp.OverwriteExisting).targetId == inboxAcc.id,
        )

        // 2. B2: Preview staleness (target edited or deleted while preview open) -> StalePreview, ZERO writes!
        val overwritePlanned = AccountSyncPlanner.applyBatchConflictPolicy(planned, overwriteSingleConflicts = true)
        val opsBeforeStale = AccountSyncPlanner.buildCommitOperations(overwritePlanned).getOrThrow()
        assertEquals(2, opsBeforeStale.size) // Overwrite INBOX + Add 163

        // Simulate user deleting inboxAcc while preview dialog was open!
        store.deleteAccount(inboxAcc.id).getOrThrow()
        val writesBeforeStale = backend.writeCount.get()
        val staleRes = store.importSyncedAccounts(opsBeforeStale)
        assertTrue("Deleted overwrite target MUST return StalePreview, not resurrect", staleRes is AccountSyncCommitResult.StalePreview)
        assertEquals("StalePreview must perform ZERO disk writes", writesBeforeStale, backend.writeCount.get())
        assertEquals("163 must NOT have been partially added", 1, store.accounts.value.size)
        assertEquals(archiveAcc.id, store.accounts.value.single().id)

        // 3. B1: Persist failure leaves original store 100% untouched!
        backend.failNextWrite = true
        val failRes = store.importSyncedAccounts(listOf(AccountSyncCommitOp.AddNew(incoming[3])))
        assertTrue(failRes is AccountSyncCommitResult.PersistFailed)
        assertEquals(1, store.accounts.value.size)
        backend.failNextWrite = false

        // 4. B1: Single atomic write for multi-account batch!
        val writesBeforeBatch = backend.writeCount.get()
        val batchRes = store.importSyncedAccounts(
            listOf(
                AccountSyncCommitOp.AddNew(incoming[0]),
                AccountSyncCommitOp.AddNew(incoming[3]),
            )
        )
        assertTrue(batchRes is AccountSyncCommitResult.Committed)
        assertEquals(2, (batchRes as AccountSyncCommitResult.Committed).addedCount)
        assertEquals("Batch commit MUST write encrypted store exactly ONCE", writesBeforeBatch + 1, backend.writeCount.get())
        assertEquals(3, store.accounts.value.size)

        // 5. B1: Keystore unreadable (keystoreError != null) MUST fail closed and NEVER overwrite original bytes!
        val originalEncryptedBytes = backend.bytes!!.clone()
        val brokenStore = LocalImapAccountStore(backend, SyncTestGcmCipher()) // different key -> decrypt fails!
        assertTrue(brokenStore.keystoreError.value != null)
        val blocked = brokenStore.importSyncedAccounts(listOf(AccountSyncCommitOp.AddNew(incoming[3])))
        assertTrue("Corrupt keystore MUST refuse import", blocked is AccountSyncCommitResult.KeystoreUnavailable)
        assertTrue("Original encrypted file bytes MUST stay intact", originalEncryptedBytes.contentEquals(backend.bytes))
    }

    @Test
    fun microsoftDefaultClientIdEquivalenceAndLiveSilentTokenPreservation() {
        val store = LocalImapAccountStore(CountingImapBackend(), SyncTestGcmCipher())

        // Seed phone Outlook account with EMPTY oauthClientId (= built-in default) and active OAuth tokens
        val msAcc = store.upsertAccount(
            LocalImapAccountConfig(
                id = "phone-ms-1",
                name = "Outlook",
                provider = "outlook",
                email = "dev@outlook.com",
                imapHost = "outlook.office365.com",
                imapPort = 993,
                authType = LocalImapAuthType.OAUTH_MICROSOFT,
                oauthClientId = "",
                oauthAccessToken = "access-v1",
                oauthRefreshToken = "refresh-v1",
                oauthTokenExpiresAtMs = 1_900_000_000_000L,
                enabled = true,
            )
        ).getOrThrow()

        // 1. PC explicitly sends DEFAULT_CLIENT_ID (equivalent to phone's "")
        val pcItemExplicitDefault = SyncedEmailAccountItem(
            provider = "outlook",
            name = "Outlook 工作",
            email = "dev@outlook.com",
            imapHost = "outlook.office365.com",
            imapPort = 993,
            authType = "oauth_microsoft",
            oauthClientId = MicrosoftOAuthClient.DEFAULT_CLIENT_ID,
            mailbox = "INBOX",
            markReadOnCopy = true,
            enabled = true,
        )
        val rawPlan1 = AccountSyncPlanner.plan(listOf(pcItemExplicitDefault), store.accounts.value)
        assertTrue("Preview button helper must promise token preservation for equivalent default clientId", rawPlan1.single().singleTargetPreservesPhoneOAuth)
        assertTrue("Preview hint must mention preserving phone token", rawPlan1.single().hint.contains("保留手机现有微软令牌"))
        val plan1 = AccountSyncPlanner.applyBatchConflictPolicy(
            rawPlan1,
            overwriteSingleConflicts = true,
        )
        assertTrue("Preview must recognize empty & default clientId equivalence", plan1.single().willPreservePhoneOAuthTokens)

        // Simulate background silent OAuth refresh occurring WHILE preview dialog is open (bumpVersion=false!)
        store.updateOAuthTokens(
            accountId = msAcc.id,
            expectedVersion = msAcc.version,
            accessToken = "access-silently-rotated-v2",
            refreshToken = "refresh-silently-rotated-v2",
            expiresAtWallMs = 1_950_000_000_000L,
            bumpVersion = false,
        ).getOrThrow()

        // Commit overwrite: MUST preserve the LIVE silently-refreshed tokens AND enabled=true!
        val res1 = store.importSyncedAccounts(AccountSyncPlanner.buildCommitOperations(plan1).getOrThrow())
        assertTrue(res1 is AccountSyncCommitResult.Committed)
        val c1 = res1 as AccountSyncCommitResult.Committed
        assertEquals(1, c1.updatedCount)
        assertEquals(1, c1.preservedOAuthCount)
        assertEquals(0, c1.pendingOAuthCount)

        val after1 = store.getAccount(msAcc.id)!!
        assertEquals("Outlook 工作", after1.name)
        assertTrue(after1.markReadOnCopy)
        assertTrue("Live enabled state must be preserved", after1.enabled)
        assertEquals("access-silently-rotated-v2", after1.oauthAccessToken)
        assertEquals("refresh-silently-rotated-v2", after1.oauthRefreshToken)

        // 2. Reverse direction: phone now has explicit DEFAULT_CLIENT_ID, PC sends "" -> STILL same identity!
        val pcItemEmptyDefault = pcItemExplicitDefault.copy(name = "Outlook 双向", oauthClientId = "")
        val plan2 = AccountSyncPlanner.applyBatchConflictPolicy(
            AccountSyncPlanner.plan(listOf(pcItemEmptyDefault), store.accounts.value),
            overwriteSingleConflicts = true,
        )
        val res2 = store.importSyncedAccounts(AccountSyncPlanner.buildCommitOperations(plan2).getOrThrow())
        assertEquals(1, (res2 as AccountSyncCommitResult.Committed).preservedOAuthCount)
        assertEquals("refresh-silently-rotated-v2", store.getAccount(msAcc.id)!!.oauthRefreshToken)

        // 3. Different custom Microsoft Client ID -> preview MUST warn & NOT promise token preservation,
        //    and commit MUST wipe old tokens and force enabled=false!
        val pcItemDifferentClient = pcItemExplicitDefault.copy(oauthClientId = "different-tenant-client-id-999")
        val rawPlan3 = AccountSyncPlanner.plan(listOf(pcItemDifferentClient), store.accounts.value)
        assertFalse("Mismatched clientId MUST NOT promise preserving phone tokens on overwrite button", rawPlan3.single().singleTargetPreservesPhoneOAuth)
        assertTrue("Mismatched clientId hint MUST warn about clearing existing auth", rawPlan3.single().hint.contains("清除手机现有微软授权"))
        val plan3 = AccountSyncPlanner.applyBatchConflictPolicy(
            rawPlan3,
            overwriteSingleConflicts = true,
        )
        assertFalse(plan3.single().willPreservePhoneOAuthTokens)
        val res3 = store.importSyncedAccounts(AccountSyncPlanner.buildCommitOperations(plan3).getOrThrow())
        val c3 = res3 as AccountSyncCommitResult.Committed
        assertEquals(0, c3.preservedOAuthCount)
        assertEquals(1, c3.pendingOAuthCount)
        val after3 = store.getAccount(msAcc.id)!!
        assertFalse("Changed Microsoft Client ID must disable until re-authorized", after3.enabled)
        assertEquals("", after3.oauthAccessToken)
        assertEquals("", after3.oauthRefreshToken)

        // 4. Completing independent Device Code OAuth in editor auto-enables previously disabled unauthorized account!
        val editorAuthorized = LocalImapEditorState.fromExisting(after3).copy(
            oauthFlow = MicrosoftOAuthFlowUiState(
                authorized = true,
                accessToken = "fresh-phone-access",
                refreshToken = "fresh-phone-refresh",
                expiresAtWallMs = 2_000_000_000_000L,
            )
        )
        val rebuilt = editorAuthorized.toConfigOrError(existingAccount = after3).getOrThrow()
        assertTrue("Completing initial independent OAuth should auto-enable account", rebuilt.enabled)
        assertEquals("fresh-phone-refresh", rebuilt.oauthRefreshToken)
    }
}
