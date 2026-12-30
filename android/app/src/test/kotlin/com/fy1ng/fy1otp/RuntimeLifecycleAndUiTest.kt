package com.fy1ng.fy1otp

import android.content.Intent
import androidx.compose.ui.graphics.Color
import com.fy1ng.fy1otp.core.AppPreferences
import com.fy1ng.fy1otp.core.CredentialStorageBackend
import com.fy1ng.fy1otp.core.CredentialStore
import com.fy1ng.fy1otp.core.EnvelopeCipher
import com.fy1ng.fy1otp.core.Fy1OtpApiClient
import com.fy1ng.fy1otp.core.IncomingOtp
import com.fy1ng.fy1otp.core.IncomingOtpAlertListener
import com.fy1ng.fy1otp.core.IncomingOtpHub
import com.fy1ng.fy1otp.core.IncomingOtpSource
import com.fy1ng.fy1otp.core.LocalImapAccountConfig
import com.fy1ng.fy1otp.core.LocalImapCoexistenceMode
import com.fy1ng.fy1otp.core.LocalImapMailRef
import com.fy1ng.fy1otp.core.MonotonicClock
import com.fy1ng.fy1otp.core.OtpRelayEngine
import com.fy1ng.fy1otp.core.PairedServerCredentials
import com.fy1ng.fy1otp.core.RuntimeLifecyclePolicy
import com.fy1ng.fy1otp.imap.ImapProviderPresets
import com.fy1ng.fy1otp.service.shouldStartRuntimeOnBoot
import com.fy1ng.fy1otp.ui.LocalImapEditorState
import com.fy1ng.fy1otp.ui.theme.LightFy1OtpPalette
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private class LifecycleFakeClock(
    @Volatile var elapsedMs: Long = 50_000L,
    @Volatile var wallMs: Long = 1_798_600_000_000L,
) : MonotonicClock {
    override fun elapsedRealtimeMs(): Long = elapsedMs
    override fun currentWallTimeMs(): Long = wallMs
}

private class PersistingInMemoryBackend(
    initialPrefs: AppPreferences = AppPreferences(deviceId = "and-lifecycle-1"),
) : CredentialStorageBackend {
    private var savedPrefs: AppPreferences = initialPrefs
    private var encBytes: ByteArray? = null

    override fun loadPreferences(): AppPreferences = savedPrefs
    override fun savePreferences(prefs: AppPreferences) {
        savedPrefs = prefs.copy(
            floatingIslandOffsetDp = prefs.floatingIslandOffsetDp.coerceIn(0, 48),
        )
    }

    override fun readEncryptedFile(): ByteArray? = encBytes?.clone()
    override fun writeEncryptedFileAtomically(bytes: ByteArray) {
        encBytes = bytes.clone()
    }

    override fun deleteEncryptedFile() {
        encBytes = null
    }
}

private class LifecycleTestCipher : EnvelopeCipher {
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

class RuntimeLifecycleAndUiTest {

    @Test
    fun standaloneLocalImapLifecycleWorksWithoutPairedServerOrSmsPermission() {
        val prefs = AppPreferences(
            monitoringEnabled = false,
            reversePushEnabled = true,
            autoStartOnBoot = true,
            localImapCoexistenceMode = LocalImapCoexistenceMode.AUTO_PAUSE_WHEN_SERVER_CONNECTED,
        )

        // Unpaired + enabled local IMAP -> FGS stays alive, no WS, no SMS heartbeat.
        assertTrue(
            RuntimeLifecyclePolicy.shouldKeepForegroundServiceAlive(
                prefs = prefs,
                hasValidServerCred = false,
                hasEnabledLocalImap = true,
            )
        )
        assertFalse(RuntimeLifecyclePolicy.shouldRunReverseWs(prefs, hasValidServerCred = false))
        assertFalse(RuntimeLifecyclePolicy.shouldSendSmsHeartbeat(prefs, hasValidServerCred = false))

        // Boot recovery works WITHOUT SMS permission!
        assertTrue(
            shouldStartRuntimeOnBoot(
                action = Intent.ACTION_BOOT_COMPLETED,
                prefs = prefs,
                hasValidServerCred = false,
                hasEnabledLocalImap = true,
                hasAnyCapturePermission = false,
            )
        )

        // Respects autoStartOnBoot = false on BOOT_COMPLETED, still resumes on MY_PACKAGE_REPLACED.
        val noBootPrefs = prefs.copy(autoStartOnBoot = false)
        assertFalse(
            shouldStartRuntimeOnBoot(
                action = Intent.ACTION_BOOT_COMPLETED,
                prefs = noBootPrefs,
                hasValidServerCred = false,
                hasEnabledLocalImap = true,
                hasAnyCapturePermission = false,
            )
        )
        assertTrue(
            shouldStartRuntimeOnBoot(
                action = Intent.ACTION_MY_PACKAGE_REPLACED,
                prefs = noBootPrefs,
                hasValidServerCred = false,
                hasEnabledLocalImap = true,
                hasAnyCapturePermission = false,
            )
        )

        // SERVER_ONLY disables standalone local IMAP FGS cleanly.
        val serverOnlyPrefs = prefs.copy(localImapCoexistenceMode = LocalImapCoexistenceMode.SERVER_ONLY)
        assertFalse(
            RuntimeLifecyclePolicy.shouldKeepForegroundServiceAlive(
                prefs = serverOnlyPrefs,
                hasValidServerCred = false,
                hasEnabledLocalImap = true,
            )
        )
        assertFalse(
            shouldStartRuntimeOnBoot(
                action = Intent.ACTION_BOOT_COMPLETED,
                prefs = serverOnlyPrefs,
                hasValidServerCred = false,
                hasEnabledLocalImap = true,
                hasAnyCapturePermission = false,
            )
        )
    }

    @Test
    fun reverseWsOnlyLifecycleKeepsFgsWithoutSmsForwardingOrSmsHeartbeat() {
        val prefs = AppPreferences(
            monitoringEnabled = false,
            reversePushEnabled = true,
            autoStartOnBoot = true,
        )

        assertTrue(
            RuntimeLifecyclePolicy.shouldKeepForegroundServiceAlive(
                prefs = prefs,
                hasValidServerCred = true,
                hasEnabledLocalImap = false,
            )
        )
        assertTrue(RuntimeLifecyclePolicy.shouldRunReverseWs(prefs, hasValidServerCred = true))
        // PC must NOT see SMS forwarding as online when only reverse WS is active.
        assertFalse(RuntimeLifecyclePolicy.shouldSendSmsHeartbeat(prefs, hasValidServerCred = true))

        // Boot recovery works WITHOUT SMS permission when reverse push is enabled!
        assertTrue(
            shouldStartRuntimeOnBoot(
                action = Intent.ACTION_BOOT_COMPLETED,
                prefs = prefs,
                hasValidServerCred = true,
                hasEnabledLocalImap = false,
                hasAnyCapturePermission = false,
            )
        )
    }

    @Test
    fun allThreePillarsActiveAndSelectiveShutdownTransitionsCleanly() {
        val allThree = AppPreferences(
            monitoringEnabled = true,
            reversePushEnabled = true,
            autoStartOnBoot = true,
            localImapCoexistenceMode = LocalImapCoexistenceMode.AUTO_PAUSE_WHEN_SERVER_CONNECTED,
        )

        assertTrue(RuntimeLifecyclePolicy.shouldKeepForegroundServiceAlive(allThree, hasValidServerCred = true, hasEnabledLocalImap = true))
        assertTrue(RuntimeLifecyclePolicy.shouldSendSmsHeartbeat(allThree, hasValidServerCred = true))
        assertTrue(RuntimeLifecyclePolicy.shouldRunReverseWs(allThree, hasValidServerCred = true))

        // Turn OFF SMS forwarding -> FGS & WS remain alive, SMS heartbeat stops.
        val noSms = allThree.copy(monitoringEnabled = false)
        assertTrue(RuntimeLifecyclePolicy.shouldKeepForegroundServiceAlive(noSms, hasValidServerCred = true, hasEnabledLocalImap = true))
        assertFalse(RuntimeLifecyclePolicy.shouldSendSmsHeartbeat(noSms, hasValidServerCred = true))
        assertTrue(RuntimeLifecyclePolicy.shouldRunReverseWs(noSms, hasValidServerCred = true))

        // Unpair server while local IMAP is enabled -> FGS stays alive for standalone local IMAP!
        assertTrue(RuntimeLifecyclePolicy.shouldKeepForegroundServiceAlive(noSms, hasValidServerCred = false, hasEnabledLocalImap = true))
        assertFalse(RuntimeLifecyclePolicy.shouldRunReverseWs(noSms, hasValidServerCred = false))

        // SMS-only boot requires capture permission.
        val smsOnly = allThree.copy(reversePushEnabled = false)
        assertFalse(
            shouldStartRuntimeOnBoot(
                action = Intent.ACTION_BOOT_COMPLETED,
                prefs = smsOnly,
                hasValidServerCred = true,
                hasEnabledLocalImap = false,
                hasAnyCapturePermission = false,
            )
        )
        assertTrue(
            shouldStartRuntimeOnBoot(
                action = Intent.ACTION_BOOT_COMPLETED,
                prefs = smsOnly,
                hasValidServerCred = true,
                hasEnabledLocalImap = false,
                hasAnyCapturePermission = true,
            )
        )

        // All paused (e.g. notification "暂停监听") -> FGS stops cleanly!
        val pausedAll = allThree.copy(monitoringEnabled = false, reversePushEnabled = false)
        assertFalse(RuntimeLifecyclePolicy.shouldKeepForegroundServiceAlive(pausedAll, hasValidServerCred = true, hasEnabledLocalImap = false))
    }

    @Test
    fun excludeFromRecentsAndAlertPreferencesPersistAcrossStoreReloads() {
        val backend = PersistingInMemoryBackend()
        val cipher = LifecycleTestCipher()
        val store1 = CredentialStore(backend = backend, cipher = cipher)

        // Defaults match product contract
        assertFalse(store1.preferences.value.excludeFromRecents)
        assertTrue(store1.preferences.value.copyAutoMarksRead)
        assertTrue(store1.preferences.value.lockScreenMaskCode)
        assertTrue(store1.preferences.value.reversePushEnabled)
        assertTrue(store1.preferences.value.autoCopyEmailOtpToClipboard)
        assertTrue(store1.preferences.value.nativeLiveUpdatesEnabled)
        assertFalse(store1.preferences.value.floatingIslandEnabled)
        assertEquals(6, store1.preferences.value.floatingIslandOffsetDp)
        assertEquals(
            LocalImapCoexistenceMode.AUTO_PAUSE_WHEN_SERVER_CONNECTED,
            store1.preferences.value.localImapCoexistenceMode,
        )

        // Toggle excludeFromRecents & alert preferences
        store1.updatePreferences {
            it.copy(
                excludeFromRecents = true,
                copyAutoMarksRead = false,
                lockScreenMaskCode = false,
                autoCopyEmailOtpToClipboard = false,
                floatingIslandEnabled = true,
                floatingIslandOffsetDp = 99, // must clamp to 48
                localImapCoexistenceMode = LocalImapCoexistenceMode.ALWAYS_LOCAL,
            )
        }

        // Fresh CredentialStore instance simulating process restart
        val store2 = CredentialStore(backend = backend, cipher = cipher)
        val reloaded = store2.preferences.value
        assertTrue(reloaded.excludeFromRecents)
        assertFalse(reloaded.copyAutoMarksRead)
        assertFalse(reloaded.lockScreenMaskCode)
        assertFalse(reloaded.autoCopyEmailOtpToClipboard)
        assertTrue(reloaded.floatingIslandEnabled)
        assertEquals(48, reloaded.floatingIslandOffsetDp)
        assertEquals(LocalImapCoexistenceMode.ALWAYS_LOCAL, reloaded.localImapCoexistenceMode)

        // Toggle back off and verify persistence
        store2.updatePreferences { it.copy(excludeFromRecents = false) }
        val store3 = CredentialStore(backend = backend, cipher = cipher)
        assertFalse(store3.preferences.value.excludeFromRecents)
    }

    @Test
    fun relayEngineSmsCaptureCallbackSuppressesSelfEchoOnOlderServersWithoutSourceDeviceId() = runBlocking {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"accepted":true,"duplicate":false,"seq":1}""")
        )
        server.start()

        val clock = LifecycleFakeClock(elapsedMs = 100_000L, wallMs = 1_798_600_000_000L)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val backend = PersistingInMemoryBackend(
            AppPreferences(monitoringEnabled = true, deviceId = "and-this-phone"),
        )
        val store = CredentialStore(backend = backend, cipher = LifecycleTestCipher())
        store.savePairedServer(
            PairedServerCredentials(
                origin = "http://127.0.0.1:${server.port}",
                authRequired = false,
                serverOtpTtlSeconds = 300,
            )
        )

        val hub = IncomingOtpHub(clock = clock, scope = scope, enableBackgroundReaper = false)
        val alertedIds = CopyOnWriteArrayList<String>()
        hub.addListener(object : IncomingOtpAlertListener {
            override fun onAlertCandidate(otp: IncomingOtp) {
                alertedIds.add(otp.id)
            }
        })

        val capturedCodes = CopyOnWriteArrayList<String>()
        val engine = OtpRelayEngine(
            credentialStore = store,
            apiClient = Fy1OtpApiClient(),
            clock = clock,
            externalScope = scope,
            onLocalSmsCodeCaptured = { code ->
                capturedCodes.add(code)
                hub.recordLocalSmsSent(code, clock.elapsedMs)
            },
        )

        try {
            engine.handleIncomingSms(
                sender = "10690123",
                body = "【招商银行】您的验证码是 739104，5分钟内有效。",
                simSlot = 1,
            )
            assertEquals(listOf("739104"), capturedCodes)

            // Older server echoes SMS back with EMPTY sourceDeviceId -> MUST be suppressed!
            val selfEchoFromOldServer = IncomingOtp(
                id = "srv_echo_1",
                code = "739104",
                channel = "sms",
                issuer = "招商银行",
                sourceLabel = "短信",
                sender = "10690123",
                snippet = "验证码 739104",
                simulated = false,
                fromSpam = false,
                sourceDeviceId = "",
                source = IncomingOtpSource.SERVER_WS,
                receivedAtWallMs = clock.wallMs,
                expiresAtWallMs = clock.wallMs + 300_000L,
                expiresAtElapsedMs = clock.elapsedMs + 300_000L,
            )
            hub.onServerOtpNew(selfEchoFromOldServer, currentDeviceId = "and-this-phone")
            assertNull(hub.getActive("srv_echo_1"))
            assertTrue(alertedIds.isEmpty())

            // Email OTP from computer MUST still alert normally!
            val emailOtp = selfEchoFromOldServer.copy(
                id = "srv_email_1",
                code = "884422",
                channel = "email",
                issuer = "GitHub",
            )
            hub.onServerOtpNew(emailOtp, currentDeviceId = "and-this-phone")
            assertNotNull(hub.getActive("srv_email_1"))
            assertEquals(listOf("srv_email_1"), alertedIds)
        } finally {
            hub.close()
            scope.cancel()
            server.shutdown()
        }
    }

    @Test
    fun localImapEditorPresetsAutoFillAndValidateCleanly() {
        // Default QQ preset
        val initial = LocalImapEditorState()
        assertEquals("qq", initial.providerId)
        assertEquals("imap.qq.com", initial.imapHost)
        assertEquals("993", initial.imapPort)
        assertFalse(initial.sendImapId)

        // Email domain auto-detection for NetEase 163 sets sendImapId = true
        val with163 = initial.withEmailUpdated("user@163.com")
        assertEquals(ImapProviderPresets.NETEASE_163.id, with163.providerId)
        assertEquals("imap.163.com", with163.imapHost)
        assertEquals("993", with163.imapPort)
        assertTrue(with163.sendImapId)

        // Missing password fails closed with clear message
        assertTrue(with163.toConfigOrError().isFailure)

        // Valid config builds cleanly
        val built = with163.copy(password = "auth-code-163", monitorSpam = true, markReadOnCopy = false)
            .toConfigOrError()
            .getOrThrow()
        assertEquals("user@163.com", built.email)
        assertEquals("imap.163.com", built.imapHost)
        assertEquals(993, built.imapPort)
        assertTrue(built.sendImapId)
        assertTrue(built.monitorSpam)
        assertFalse(built.markReadOnCopy)

        // Editing existing account preserves password when draft password is blank
        val existing = LocalImapAccountConfig(
            id = "imap-existing-1",
            version = 2L,
            name = "QQ 邮箱",
            provider = "qq",
            email = "test@qq.com",
            imapHost = "imap.qq.com",
            imapPort = 993,
            password = "saved-secret-password",
        )
        val editEditor = LocalImapEditorState.fromExisting(existing)
        assertTrue(editEditor.hasExistingPassword)
        assertEquals("", editEditor.password)
        val editedCfg = editEditor.copy(monitorSpam = true)
            .toConfigOrError(existingPassword = existing.password)
            .getOrThrow()
        assertEquals("imap-existing-1", editedCfg.id)
        assertEquals("saved-secret-password", editedCfg.password)
        assertTrue(editedCfg.monitorSpam)
    }

    @Test
    fun markOtpReadAndAwaitSuspendsForServerCallAndSkipsImapIdsAfterProcessKill() = runBlocking {
        val clock = LifecycleFakeClock(elapsedMs = 100_000L, wallMs = 1_798_600_000_000L)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val hub = IncomingOtpHub(clock = clock, scope = scope, enableBackgroundReaper = false)
        val dismissedIds = CopyOnWriteArrayList<String>()
        hub.addListener(object : IncomingOtpAlertListener {
            override fun onDismissOtpAlert(otpId: String) {
                dismissedIds.add(otpId)
            }
        })

        try {
            // 1. Server WS OTP: locally dismissed immediately AND awaits suspending server mark-used call!
            val serverOtp = IncomingOtp(
                id = "srv_await_1",
                code = "482910",
                channel = "email",
                issuer = "GitHub",
                sourceLabel = "Gmail",
                sender = "noreply@github.com",
                snippet = "482910",
                simulated = false,
                fromSpam = false,
                sourceDeviceId = "",
                source = IncomingOtpSource.SERVER_WS,
                receivedAtWallMs = clock.wallMs,
                expiresAtWallMs = clock.wallMs + 300_000L,
                expiresAtElapsedMs = clock.elapsedMs + 300_000L,
            )
            hub.onServerOtpNew(serverOtp, currentDeviceId = "and-self")

            var serverCallCompleted = false
            val serverMarked = CopyOnWriteArrayList<String>()
            val imapMarked = CopyOnWriteArrayList<LocalImapMailRef>()
            markOtpReadAndAwait(
                otpId = "srv_await_1",
                incomingOtpHub = hub,
                syncRemote = true,
                markServerUsed = { id ->
                    // Local hub removal MUST already have happened before network I/O finishes!
                    assertNull(hub.getActive(id))
                    delay(40L)
                    serverMarked.add(id)
                    serverCallCompleted = true
                },
                enqueueLocalImapMarkRead = { imapMarked.add(it) },
            )
            // Must NOT return before suspending server call finished!
            assertTrue(serverCallCompleted)
            assertEquals(listOf("srv_await_1"), serverMarked)
            assertTrue(imapMarked.isEmpty())
            assertTrue(dismissedIds.contains("srv_await_1"))

            // 2. Local IMAP OTP in RAM: routes strictly to enqueueLocalImapMarkRead, NEVER hits server!
            val ref = LocalImapMailRef("acc1", 1L, "INBOX", 42L, 777L, autoMarkEligible = true)
            val imapOtp = serverOtp.copy(
                id = "imap:acc1:INBOX:42:777",
                code = "918273",
                issuer = "Adobe",
                sender = "noreply@adobe.com",
                source = IncomingOtpSource.LOCAL_IMAP,
                localImapRef = ref,
            )
            hub.onLocalImapOtp(imapOtp)
            markOtpReadAndAwait(
                otpId = imapOtp.id,
                incomingOtpHub = hub,
                syncRemote = true,
                markServerUsed = { serverMarked.add(it) },
                enqueueLocalImapMarkRead = { imapMarked.add(it) },
            )
            assertNull(hub.getActive(imapOtp.id))
            assertEquals(listOf(ref), imapMarked)
            assertEquals(listOf("srv_await_1"), serverMarked)

            // 3. Process-kill RAM miss (`existing == null`):
            //    - `imap:` prefix MUST NOT call server `markOtpUsed`!
            //    - Server OTP ID MUST still await `markServerUsed`!
            markOtpReadAndAwait(
                otpId = "imap:acc1:INBOX:42:999",
                incomingOtpHub = hub,
                syncRemote = true,
                markServerUsed = { serverMarked.add(it) },
                enqueueLocalImapMarkRead = { imapMarked.add(it) },
            )
            assertEquals(listOf("srv_await_1"), serverMarked)

            markOtpReadAndAwait(
                otpId = "srv_killed_2",
                incomingOtpHub = hub,
                syncRemote = true,
                markServerUsed = { id ->
                    delay(20L)
                    serverMarked.add(id)
                },
                enqueueLocalImapMarkRead = { imapMarked.add(it) },
            )
            assertEquals(listOf("srv_await_1", "srv_killed_2"), serverMarked)
        } finally {
            hub.close()
            scope.cancel()
        }
    }

    @Test
    fun activeNetworkChangeTrackerIgnoresInitialAndSecondaryFlickerButDetectsDefaultAndVpnChanges() {
        val tracker = ActiveNetworkChangeTracker(initialActive = "wifi-1", initialActiveIsVpn = false)

        // Initial callback for already-active Wi-Fi must NOT trigger reconnect storm.
        assertFalse(tracker.onAvailable("wifi-1", currentActive = "wifi-1", isVpn = false))

        // Unrelated secondary cellular/IMS interface flickering while Wi-Fi stays default must NOT trigger reconnect.
        assertFalse(tracker.onAvailable("cell-ims-2", currentActive = "wifi-1", isVpn = false))
        assertFalse(tracker.onLost("cell-ims-2", currentActive = "wifi-1"))

        // VPN / Tailscale attaching & detaching MUST trigger reconnect even if default activeNetwork stays Wi-Fi.
        assertTrue(tracker.onAvailable("vpn-tailscale", currentActive = "wifi-1", isVpn = true))
        assertFalse(tracker.onAvailable("vpn-tailscale", currentActive = "wifi-1", isVpn = true))
        assertTrue(tracker.onLost("vpn-tailscale", currentActive = "wifi-1"))

        // Active Wi-Fi dropping to 5G MUST trigger reconnect.
        assertTrue(tracker.onLost("wifi-1", currentActive = "cell-5g"))

        // Switching back to new Wi-Fi MUST trigger reconnect.
        assertTrue(tracker.onAvailable("wifi-2", currentActive = "wifi-2", isVpn = false))

        // Dropping active Wi-Fi completely to offline and recovering MUST trigger reconnect.
        assertTrue(tracker.onLost("wifi-2", currentActive = null))
        assertTrue(tracker.onAvailable("wifi-3", currentActive = "wifi-3", isVpn = false))
    }

    @Test
    fun pureLightPaletteInvariantsHold() {
        assertFalse(LightFy1OtpPalette.isDark)
        assertEquals(Color(0xFFF3F5F8), LightFy1OtpPalette.bg)
        assertEquals(Color(0xFFFFFFFF), LightFy1OtpPalette.surface)
        assertEquals(Color(0xFF0284C7), LightFy1OtpPalette.accentStrong)
        assertEquals(Color(0xFF0D1017), LightFy1OtpPalette.ink)
    }
}
