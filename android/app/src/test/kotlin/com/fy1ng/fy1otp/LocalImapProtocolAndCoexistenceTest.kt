package com.fy1ng.fy1otp

import com.fy1ng.fy1otp.core.EnvelopeCipher
import com.fy1ng.fy1otp.core.ImapWorkerState
import com.fy1ng.fy1otp.core.IncomingOtp
import com.fy1ng.fy1otp.core.IncomingOtpSource
import com.fy1ng.fy1otp.core.LocalImapAccountConfig
import com.fy1ng.fy1otp.core.LocalImapCoexistenceMode
import com.fy1ng.fy1otp.core.LocalImapMailRef
import com.fy1ng.fy1otp.core.MonotonicClock
import com.fy1ng.fy1otp.core.OtpExtractor
import com.fy1ng.fy1otp.core.ServerSyncConnectionState
import com.fy1ng.fy1otp.imap.CoexistenceDecision
import com.fy1ng.fy1otp.imap.DirectImapClient
import com.fy1ng.fy1otp.imap.ImapProviderPresets
import com.fy1ng.fy1otp.imap.ImapWireReader
import com.fy1ng.fy1otp.imap.LocalImapAccountStore
import com.fy1ng.fy1otp.imap.LocalImapCoexistenceController
import com.fy1ng.fy1otp.imap.LocalImapManager
import com.fy1ng.fy1otp.imap.LocalImapStorageBackend
import com.fy1ng.fy1otp.imap.LocalImapWorkerTuning
import com.fy1ng.fy1otp.imap.MimeEmailParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private class FakeImapClock(
    @Volatile var elapsedMs: Long = 10_000L,
    @Volatile var wallMs: Long = System.currentTimeMillis(),
) : MonotonicClock {
    override fun elapsedRealtimeMs(): Long = elapsedMs
    override fun currentWallTimeMs(): Long = wallMs

    fun advanceMs(deltaMs: Long) {
        elapsedMs += deltaMs
        wallMs += deltaMs
    }
}

private class InMemoryImapBackend : LocalImapStorageBackend {
    @Volatile
    var bytes: ByteArray? = null

    override fun readEncryptedFile(): ByteArray? = bytes?.clone()
    override fun writeEncryptedFileAtomically(bytes: ByteArray) {
        this.bytes = bytes.clone()
    }

    override fun deleteEncryptedFile() {
        bytes = null
    }
}

private class TestAesGcmCipher(
    @Volatile var failDecrypt: Boolean = false,
) : EnvelopeCipher {
    private val key: SecretKey = KeyGenerator.getInstance("AES").apply {
        init(256, SecureRandom())
    }.generateKey()

    override fun encrypt(plaintext: ByteArray): Pair<ByteArray, ByteArray> {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        return cipher.iv to cipher.doFinal(plaintext)
    }

    override fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray {
        if (failDecrypt) throw SecurityException("Simulated AndroidKeyStore key invalidated")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        return cipher.doFinal(ciphertext)
    }
}

private data class MockImapMessage(
    val uid: Long,
    val internalDateWallMs: Long,
    val rawBytes: ByteArray,
    var seen: Boolean = false,
)

/**
 * Real loopback TCP `ServerSocket` Mock IMAP4rev1 + IDLE + ID server for deterministic protocol testing.
 * Supports:
 * - Delayed greeting (to prove client never pipelines LOGIN before `* OK`)
 * - Synchronizing literal LOGIN (`{N}\r\n` + `+ Ready\r\n`)
 * - RFC 3501 `(lastUid+1):*` tail-repeat behavior (returning highest UID even when `startUid > highestUid`)
 * - Raw GB18030 binary literals containing embedded `A001 OK` and `* 99 EXISTS`
 * - `UIDVALIDITY` change + connection drop simulation
 * - `EXAMINE` vs `SELECT` tracking, `BODY.PEEK` vs non-PEEK tracking, `UID STORE \Seen` capture
 * - Single-connection `\Junk` discovery & mailbox switching
 */
private class LoopbackMockImapServer(
    initialInbox: List<MockImapMessage> = emptyList(),
    initialJunk: List<MockImapMessage> = emptyList(),
    val greetingDelayMs: Long = 0L,
    val advertiseIdle: Boolean = true,
    val enableJunk: Boolean = false,
    val expectedPassword: String? = null,
    val rejectAuth: Boolean = false,
    val suppressPushOnExamine: Boolean = false,
    val staleViewUntilReselect: Boolean = false,
) : Closeable {
    private val serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    val port: Int = serverSocket.localPort

    private val lock = Any()
    private val inboxMessages = ArrayList(initialInbox)
    private val junkMessages = ArrayList(initialJunk)
    private val activeSockets = CopyOnWriteArrayList<Socket>()

    @Volatile
    var uidValidity: Long = 1001L
    @Volatile
    var junkUidValidity: Long = 2002L
    @Volatile
    var failAuthNow: Boolean = rejectAuth
    @Volatile
    var onJunkSelected: (() -> Unit)? = null
    val dropNextConnections = AtomicInteger(0)

    fun addInboxMessageSilently(msg: MockImapMessage) {
        synchronized(lock) {
            inboxMessages.add(msg)
        }
    }

    fun hasActiveIdleSocket(): Boolean = idleSocket != null

    @Volatile
    private var idleSocket: Socket? = null
    @Volatile
    private var idleOut: BufferedOutputStream? = null
    @Volatile
    private var idleSelectedReadOnly: Boolean = false

    val prematureBytesBeforeGreeting = AtomicBoolean(false)
    val connectionCount = AtomicInteger(0)
    val maxConcurrentConnections = AtomicInteger(0)
    private val currentConnections = AtomicInteger(0)
    val sawImapIdBeforeSelect = AtomicBoolean(false)
    val sawLiteralLogin = AtomicBoolean(false)
    val usedExamine = AtomicBoolean(false)
    val usedSelectRw = AtomicBoolean(false)
    val usedPeek = AtomicBoolean(false)
    val usedNonPeek = AtomicBoolean(false)
    val timerFetchAttachedBody = AtomicBoolean(false)
    val lastLoginCredentials = CopyOnWriteArrayList<Pair<String, String>>()
    val storedSeenUids = CopyOnWriteArrayList<Long>()
    val recordedFetchCommands = CopyOnWriteArrayList<String>()

    @Volatile
    private var running = true

    private val acceptThread = Thread({
        while (running) {
            val sock = try {
                serverSocket.accept()
            } catch (_: Exception) {
                break
            }
            activeSockets.add(sock)
            val cur = currentConnections.incrementAndGet()
            while (true) {
                val prevMax = maxConcurrentConnections.get()
                if (cur <= prevMax || maxConcurrentConnections.compareAndSet(prevMax, cur)) break
            }
            connectionCount.incrementAndGet()
            Thread({ handleConnection(sock) }, "mock-imap-conn-${sock.port}").apply {
                isDaemon = true
                start()
            }
        }
    }, "mock-imap-accept").apply {
        isDaemon = true
        start()
    }

    fun pushInboxMessage(msg: MockImapMessage) {
        val count: Int
        val out: BufferedOutputStream?
        val suppress: Boolean
        synchronized(lock) {
            inboxMessages.add(msg)
            count = inboxMessages.size
            out = idleOut
            suppress = suppressPushOnExamine && idleSelectedReadOnly
        }
        if (out != null && !suppress) {
            try {
                synchronized(out) {
                    out.write("* $count EXISTS\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                    out.flush()
                }
            } catch (_: Exception) {
            }
        }
    }

    fun anyMessageMarkedSeen(): Boolean = synchronized(lock) {
        inboxMessages.any { it.seen } || junkMessages.any { it.seen }
    }

    fun pushJunkMessage(msg: MockImapMessage) {
        synchronized(lock) {
            junkMessages.add(msg)
        }
    }

    fun resetInboxWithNewUidValidity(newUidValidity: Long, newMessages: List<MockImapMessage>) {
        synchronized(lock) {
            uidValidity = newUidValidity
            inboxMessages.clear()
            inboxMessages.addAll(newMessages)
        }
        dropAllActiveConnections()
    }

    fun dropAllActiveConnections() {
        for (s in activeSockets.toList()) {
            runCatching { s.close() }
        }
    }

    private fun handleConnection(sock: Socket) {
        try {
            if (dropNextConnections.getAndUpdate { if (it > 0) it - 1 else 0 } > 0) {
                return
            }
            val input = BufferedInputStream(sock.getInputStream())
            val output = BufferedOutputStream(sock.getOutputStream())

            fun sendAscii(text: String) {
                synchronized(output) {
                    output.write(text.toByteArray(StandardCharsets.ISO_8859_1))
                    output.flush()
                }
            }

            if (greetingDelayMs > 0L) {
                sock.soTimeout = greetingDelayMs.toInt()
                try {
                    val b = input.read()
                    if (b >= 0) {
                        prematureBytesBeforeGreeting.set(true)
                        // Drop silently like strict QQ XMIMAP4Server!
                        return
                    }
                } catch (_: java.net.SocketTimeoutException) {
                }
                sock.soTimeout = 0
            }

            sendAscii("* OK [CAPABILITY IMAP4rev1 AUTH=LOGIN] MockIMAP Ready\r\n")

            var inIdle = false
            var idleTag = ""
            var selectedJunk = false
            var selectedReadOnly = false
            var visibleCount = -1
            var sawIdOnThisConn = false
            var sawSelectOnThisConn = false

            while (running && !sock.isClosed) {
                val line = readAsciiLine(input) ?: return
                if (inIdle) {
                    if (line.trim().equals("DONE", ignoreCase = true)) {
                        synchronized(lock) {
                            if (idleSocket === sock) {
                                idleSocket = null
                                idleOut = null
                            }
                        }
                        inIdle = false
                        sendAscii("$idleTag OK IDLE terminated\r\n")
                    }
                    continue
                }

                val firstSp = line.indexOf(' ')
                if (firstSp <= 0) continue
                val tag = line.substring(0, firstSp)
                val rest = line.substring(firstSp + 1)
                val secondSp = rest.indexOf(' ')
                val cmd = (if (secondSp < 0) rest else rest.substring(0, secondSp)).uppercase(Locale.US)
                val args = if (secondSp < 0) "" else rest.substring(secondSp + 1)

                when (cmd) {
                    "LOGIN" -> {
                        val parsedArgs = parseLoginArgs(args, input) {
                            sawLiteralLogin.set(true)
                            sendAscii("+ Ready for literal data\r\n")
                        }
                        val user = parsedArgs.getOrNull(0).orEmpty()
                        val pass = parsedArgs.getOrNull(1).orEmpty()
                        lastLoginCredentials.add(user to pass)
                        if (failAuthNow || (expectedPassword != null && pass != expectedPassword)) {
                            sendAscii("$tag NO [AUTHENTICATIONFAILED] Invalid credentials\r\n")
                        } else {
                            sendAscii("$tag OK LOGIN completed\r\n")
                        }
                    }

                    "CAPABILITY" -> {
                        val caps = buildString {
                            append("IMAP4rev1 ID SPECIAL-USE")
                            if (advertiseIdle) append(" IDLE")
                        }
                        sendAscii("* CAPABILITY $caps\r\n")
                        sendAscii("$tag OK CAPABILITY completed\r\n")
                    }

                    "ID" -> {
                        sawIdOnThisConn = true
                        if (!sawSelectOnThisConn) {
                            sawImapIdBeforeSelect.set(true)
                        }
                        sendAscii("* ID (\"name\" \"MockIMAP\")\r\n")
                        sendAscii("$tag OK ID completed\r\n")
                    }

                    "LIST" -> {
                        sendAscii("* LIST () \"/\" \"INBOX\"\r\n")
                        if (enableJunk) {
                            sendAscii("* LIST (\\Junk) \"/\" \"Junk\"\r\n")
                        }
                        sendAscii("$tag OK LIST completed\r\n")
                    }

                    "STATUS" -> {
                        val isJunk = args.contains("junk", ignoreCase = true)
                        val (cnt, nextUid, uv) = synchronized(lock) {
                            val list = if (isJunk) junkMessages else inboxMessages
                            val uvVal = if (isJunk) junkUidValidity else uidValidity
                            val maxUid = list.maxOfOrNull { it.uid } ?: 0L
                            Triple(list.size, maxUid + 1L, uvVal)
                        }
                        val mb = if (isJunk) "Junk" else "INBOX"
                        sendAscii("* STATUS \"$mb\" (MESSAGES $cnt UIDNEXT $nextUid UIDVALIDITY $uv)\r\n")
                        sendAscii("$tag OK STATUS completed\r\n")
                    }

                    "EXAMINE", "SELECT" -> {
                        sawSelectOnThisConn = true
                        if (sawIdOnThisConn) sawImapIdBeforeSelect.set(true)
                        selectedJunk = args.contains("junk", ignoreCase = true)
                        selectedReadOnly = (cmd == "EXAMINE")
                        if (selectedJunk) {
                            onJunkSelected?.invoke()
                        }
                        if (!selectedJunk) {
                            if (cmd == "EXAMINE") usedExamine.set(true) else usedSelectRw.set(true)
                        }
                        val (cnt, nextUid, uv) = synchronized(lock) {
                            val list = if (selectedJunk) junkMessages else inboxMessages
                            val uvVal = if (selectedJunk) junkUidValidity else uidValidity
                            val maxUid = list.maxOfOrNull { it.uid } ?: 0L
                            Triple(list.size, maxUid + 1L, uvVal)
                        }
                        visibleCount = cnt
                        sendAscii("* $cnt EXISTS\r\n")
                        sendAscii("* OK [UIDVALIDITY $uv] UIDs valid\r\n")
                        sendAscii("* OK [UIDNEXT $nextUid] Predicted next UID\r\n")
                        if (cmd == "EXAMINE") {
                            sendAscii("$tag OK [READ-ONLY] EXAMINE completed\r\n")
                        } else {
                            sendAscii("$tag OK [READ-WRITE] SELECT completed\r\n")
                        }
                    }

                    "IDLE" -> {
                        synchronized(lock) {
                            idleSocket = sock
                            idleOut = output
                            idleSelectedReadOnly = selectedReadOnly
                        }
                        inIdle = true
                        idleTag = tag
                        sendAscii("+ idling\r\n")
                    }

                    "NOOP" -> {
                        sendAscii("$tag OK NOOP completed\r\n")
                    }

                    "FETCH" -> {
                        val sp = args.indexOf(' ')
                        if (sp > 0) {
                            handleFetch(
                                output = output,
                                tag = tag,
                                byUid = false,
                                setStr = args.substring(0, sp),
                                items = args.substring(sp + 1),
                                isJunk = selectedJunk,
                                visibleCount = visibleCount,
                            )
                        } else {
                            sendAscii("$tag OK FETCH completed\r\n")
                        }
                    }

                    "UID" -> {
                        val parts = args.split(' ', limit = 3)
                        if (parts.size == 3 && parts[0].equals("FETCH", ignoreCase = true)) {
                            recordedFetchCommands.add("UID FETCH ${parts[1]} ${parts[2]}")
                            handleFetch(
                                output = output,
                                tag = tag,
                                byUid = true,
                                setStr = parts[1],
                                items = parts[2],
                                isJunk = selectedJunk,
                                visibleCount = visibleCount,
                            )
                        } else if (parts.size == 3 && parts[0].equals("STORE", ignoreCase = true)) {
                            handleUidStore(output, tag, parts[1], parts[2], selectedJunk)
                        } else {
                            sendAscii("$tag OK\r\n")
                        }
                    }

                    "LOGOUT" -> {
                        sendAscii("* BYE logging out\r\n")
                        sendAscii("$tag OK LOGOUT completed\r\n")
                        return
                    }

                    else -> sendAscii("$tag OK\r\n")
                }
            }
        } catch (_: Exception) {
        } finally {
            synchronized(lock) {
                if (idleSocket === sock) {
                    idleSocket = null
                    idleOut = null
                }
            }
            activeSockets.remove(sock)
            currentConnections.decrementAndGet()
            runCatching { sock.close() }
        }
    }

    private fun handleFetch(
        output: BufferedOutputStream,
        tag: String,
        byUid: Boolean,
        setStr: String,
        items: String,
        isJunk: Boolean,
        visibleCount: Int = -1,
    ) {
        val upper = items.uppercase(Locale.US)
        val wantsBody = upper.contains("BODY")
        val isPeek = upper.contains("BODY.PEEK")
        if (wantsBody) {
            if (isPeek) usedPeek.set(true) else usedNonPeek.set(true)
        }

        val matched: List<Pair<Int, MockImapMessage>> = synchronized(lock) {
            val rawList = if (isJunk) junkMessages else inboxMessages
            val list = if (staleViewUntilReselect && visibleCount in 0 until rawList.size) {
                rawList.subList(0, visibleCount)
            } else {
                rawList
            }
            val rows = ArrayList<Pair<Int, MockImapMessage>>()
            for (idx in list.indices) {
                val m = list[idx]
                val num = if (byUid) m.uid else (idx + 1).toLong()
                if (matchesImapSet(setStr, num)) {
                    if (wantsBody && !isPeek) m.seen = true
                    rows.add((idx + 1) to m)
                }
            }
            // RFC 3501 `(lastUid+1):*` real-world tail-repeat behavior: when querying `N:*` where
            // N exceeds the highest existing UID, IMAP servers return the highest existing message!
            if (byUid && rows.isEmpty() && setStr.endsWith(":*") && list.isNotEmpty()) {
                val highestIdx = list.indices.maxByOrNull { list[it].uid }!!
                rows.add((highestIdx + 1) to list[highestIdx])
            }
            rows
        }

        synchronized(output) {
            // Emit in reverse order intentionally to verify client UID sorting!
            for (i in matched.lastIndex downTo 0) {
                val (seq, msg) = matched[i]
                val buf = ByteArrayOutputStream()
                val header = StringBuilder()
                header.append("* $seq FETCH (UID ${msg.uid}")
                if (upper.contains("INTERNALDATE")) {
                    val fmt = DateTimeFormatter.ofPattern("dd-MMM-yyyy HH:mm:ss +0000", Locale.US)
                    val formatted = fmt.format(Instant.ofEpochMilli(msg.internalDateWallMs).atZone(ZoneOffset.UTC))
                    header.append(" INTERNALDATE \"$formatted\"")
                }
                if (upper.contains("RFC822.SIZE")) {
                    header.append(" RFC822.SIZE ${msg.rawBytes.size}")
                }
                if (wantsBody) {
                    val section = if (upper.contains("<0.")) "BODY[]<0>" else "BODY[]"
                    header.append(" $section {${msg.rawBytes.size}}\r\n")
                    buf.write(header.toString().toByteArray(StandardCharsets.ISO_8859_1))
                    buf.write(msg.rawBytes)
                    buf.write(")\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                } else {
                    header.append(")\r\n")
                    buf.write(header.toString().toByteArray(StandardCharsets.ISO_8859_1))
                }
                output.write(buf.toByteArray())
            }
            output.write("$tag OK FETCH completed\r\n".toByteArray(StandardCharsets.ISO_8859_1))
            output.flush()
        }
    }

    private fun handleUidStore(
        output: BufferedOutputStream,
        tag: String,
        setStr: String,
        args: String,
        isJunk: Boolean,
    ) {
        if (args.uppercase(Locale.US).contains("\\SEEN")) {
            synchronized(lock) {
                val list = if (isJunk) junkMessages else inboxMessages
                for (m in list) {
                    if (matchesImapSet(setStr, m.uid)) {
                        m.seen = true
                        storedSeenUids.add(m.uid)
                    }
                }
            }
        }
        synchronized(output) {
            output.write("$tag OK STORE completed\r\n".toByteArray(StandardCharsets.ISO_8859_1))
            output.flush()
        }
    }

    private fun parseLoginArgs(
        initialArgs: String,
        input: BufferedInputStream,
        sendContinuation: () -> Unit,
    ): List<String> {
        val tokens = ArrayList<String>(2)
        var current = initialArgs
        while (tokens.size < 2) {
            val trimmed = current.trimStart()
            if (trimmed.isEmpty()) break
            if (trimmed.startsWith('"')) {
                val end = trimmed.indexOf('"', 1)
                if (end < 0) break
                tokens.add(trimmed.substring(1, end))
                current = trimmed.substring(end + 1)
            } else if (trimmed.startsWith('{') && trimmed.endsWith('}')) {
                val len = trimmed.substring(1, trimmed.length - 1).toInt()
                sendContinuation()
                val raw = readExact(input, len)
                tokens.add(String(raw, StandardCharsets.UTF_8))
                current = readAsciiLine(input) ?: ""
            } else {
                val sp = trimmed.indexOf(' ')
                if (sp < 0) {
                    tokens.add(trimmed)
                    current = ""
                } else {
                    tokens.add(trimmed.substring(0, sp))
                    current = trimmed.substring(sp + 1)
                }
            }
        }
        return tokens
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val buf = ByteArrayOutputStream()
        var any = false
        while (true) {
            val b = input.read()
            if (b < 0) return if (any) String(buf.toByteArray(), StandardCharsets.ISO_8859_1) else null
            any = true
            if (b == '\n'.code) break
            buf.write(b)
        }
        val raw = buf.toByteArray()
        val len = if (raw.isNotEmpty() && raw[raw.lastIndex] == '\r'.code.toByte()) raw.size - 1 else raw.size
        return String(raw, 0, len, StandardCharsets.ISO_8859_1)
    }

    private fun readExact(input: BufferedInputStream, len: Int): ByteArray {
        val out = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = input.read(out, off, len - off)
            if (n < 0) throw java.io.EOFException("EOF reading literal")
            off += n
        }
        return out
    }

    private fun matchesImapSet(setStr: String, num: Long): Boolean {
        for (part in setStr.split(',')) {
            if (part.contains(':')) {
                val bounds = part.split(':', limit = 2)
                val lo = bounds[0].toLongOrNull() ?: continue
                val hi = if (bounds[1] == "*") Long.MAX_VALUE else (bounds[1].toLongOrNull() ?: continue)
                if (num in lo..hi) return true
            } else {
                if (part.toLongOrNull() == num) return true
            }
        }
        return false
    }

    override fun close() {
        running = false
        runCatching { serverSocket.close() }
        dropAllActiveConnections()
        runCatching { acceptThread.join(1_000) }
    }
}

private suspend fun waitUntil(timeoutMs: Long = 5_000L, predicate: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        if (predicate()) return
        delay(20L)
    }
    assertTrue("Timed out after ${timeoutMs}ms waiting for condition", predicate())
}

class LocalImapProtocolAndCoexistenceTest {

    @Test
    fun emailExtractionStripsHiddenHtmlDecoysHandlesMultilingualAndBlocksPromoAutoMark() {
        // 1. Adobe EN HTML with void <img style="display:none"> tracking pixel, visible opacity:0.95, and footer number
        val adobe = OtpExtractor.extractEmail(
            sender = "message@adobe.com",
            senderName = "Adobe",
            subject = "Verification code",
            htmlBody = """
                <html>
                <head><style>.code { color: #123456; }</style></head>
                <body>
                    <img src="https://t.adobe.com/open.gif" style="display:none;" />
                    <div style="display:none">999999</div>
                    <span style="visibility:hidden">888888</span>
                    <span style="opacity: 0.0 !important;">777777</span>
                    <div hidden>666666</div>
                    <div aria-hidden="true">555555</div>
                    <div style="opacity: 0.95;">
                        <p>Your verification code is:</p>
                        <p><b>006085</b></p>
                    </div>
                    <footer>Adobe Systems Limited. Registered number: 344992</footer>
                </body>
                </html>
            """.trimIndent(),
        )
        assertTrue(adobe.found)
        assertEquals("006085", adobe.code)
        assertEquals("Adobe", adobe.issuer)
        assertTrue(adobe.autoMarkEligible)

        // 2. Cloudflare Chinese email with stacked single-digit lines + plain-text placeholder fallback
        val cloudflare = OtpExtractor.extractEmail(
            sender = "no-reply@notify.mail.cloudflare.com",
            senderName = "",
            subject = "安全验证",
            textBody = "Please view this email in an HTML-capable client.",
            htmlBody = """
                <html><body>
                    <div style="display:none"><p>111111</div>
                    <p>您的登录验证码如下（10分钟内有效）：</p>
                    <div>4</div><div>8</div><div>2</div><div>9</div><div>1</div><div>0</div>
                </body></html>
            """.trimIndent(),
        )
        assertTrue(cloudflare.found)
        assertEquals("482910", cloudflare.code)
        assertEquals("cloudflare", cloudflare.issuer)
        assertEquals(600, cloudflare.ttlSeconds)
        assertTrue(cloudflare.autoMarkEligible)

        // 3. Cross-representation promo-code disqualifier: plain text looks like OTP, HTML reveals promo code!
        val promoCombo = OtpExtractor.extractEmail(
            sender = "deals@store.example.com",
            senderName = "Store",
            subject = "Special offer",
            textBody = "Your verification code is 739104.",
            htmlBody = "<p>Enjoy 20% off with this <b>promo code</b> 739104 at checkout!</p>",
        )
        assertTrue(promoCombo.found)
        assertEquals("739104", promoCombo.code)
        assertFalse("Promo disqualifier across HTML must block autoMarkEligible", promoCombo.autoMarkEligible)

        // 4. Pure discount / pickup / order code must NEVER be autoMarkEligible
        val discount = OtpExtractor.extractEmail(
            sender = "promo@shop.example.com",
            subject = "Weekend sale",
            textBody = "Use discount code: 482910 at checkout for 20% off.",
        )
        assertFalse(discount.autoMarkEligible)
    }

    @Test
    fun wireReaderAndMimeParserHandleGb18030LiteralWithEmbeddedProtocolLinesAndCapOverflow() {
        val gb18030 = Charset.forName("GB18030")
        val rawBodyStr = buildString {
            append("From: =?GBK?B?")
            append(Base64.getEncoder().encodeToString("校园认证".toByteArray(gb18030)))
            append("?= <sso@mail.whpu.edu.cn>\r\n")
            append("Subject: =?GB18030?B?")
            append(Base64.getEncoder().encodeToString("登录验证码".toByteArray(gb18030)))
            append("?=\r\n")
            append("Content-Type: text/plain; charset=gb18030\r\n")
            append("\r\n")
            append("您的验证码为：739104，5分钟内有效。\r\n")
            // Deliberately embed IMAP framing spoofing lines inside the email payload!
            append("* 99 EXISTS\r\n")
            append("A001 OK FETCH completed\r\n")
        }
        val gb18030Bytes = rawBodyStr.toByteArray(gb18030)

        // Feed exact wire response + subsequent tagged OK into ImapWireReader
        val wireOut = ByteArrayOutputStream()
        wireOut.write("* 1 FETCH (UID 42 RFC822.SIZE ${gb18030Bytes.size} BODY[]<0> {${gb18030Bytes.size}}\r\n".toByteArray(StandardCharsets.ISO_8859_1))
        wireOut.write(gb18030Bytes)
        wireOut.write(")\r\nA001 OK FETCH completed\r\n".toByteArray(StandardCharsets.ISO_8859_1))

        val reader = ImapWireReader(ByteArrayInputStream(wireOut.toByteArray()))
        val fetchResp = reader.readResponse()
        assertNotNull(fetchResp)
        assertEquals(1, fetchResp!!.literals.size)
        assertFalse(fetchResp.literals[0].truncated)
        assertTrue(fetchResp.literals[0].bytes.contentEquals(gb18030Bytes))

        val taggedResp = reader.readResponse()
        assertNotNull(taggedResp)
        assertEquals("A001 OK FETCH completed", taggedResp!!.firstLine)
        assertNull(reader.readResponse())

        val parsed = MimeEmailParser.parse(fetchResp.literals[0].bytes)
        assertEquals("登录验证码", parsed.subject)
        assertEquals("校园认证", parsed.fromName)
        assertEquals("sso@mail.whpu.edu.cn", parsed.fromAddress)
        assertTrue(parsed.textBody.contains("739104"))

        // Also test 256 KiB literal cap drains overflow cleanly without desyncing framing
        val oversizedBytes = ByteArray(300 * 1024) { 'X'.code.toByte() }
        val capWire = ByteArrayOutputStream()
        capWire.write("* 2 FETCH (UID 43 BODY[] {${oversizedBytes.size}}\r\n".toByteArray(StandardCharsets.ISO_8859_1))
        capWire.write(oversizedBytes)
        capWire.write(")\r\nA002 OK FETCH completed\r\n".toByteArray(StandardCharsets.ISO_8859_1))

        val capReader = ImapWireReader(ByteArrayInputStream(capWire.toByteArray()))
        val capFetch = capReader.readResponse()!!
        assertEquals(ImapWireReader.MAX_LITERAL_BYTES, capFetch.literals[0].bytes.size)
        assertEquals(oversizedBytes.size, capFetch.literals[0].declaredLength)
        assertTrue(capFetch.literals[0].truncated)
        assertEquals("A002 OK FETCH completed", capReader.readResponse()!!.firstLine)
    }

    @Test
    fun encryptedLocalImapStoreProtectsSecretsBumpsVersionAndFailsClosedOnKeystoreError() {
        val backend = InMemoryImapBackend()
        val cipher = TestAesGcmCipher()
        val store = LocalImapAccountStore(backend, cipher)

        val created = store.upsertAccount(
            LocalImapAccountConfig(
                id = "",
                name = "QQ 主邮箱",
                provider = "qq",
                email = "user@qq.com",
                imapHost = ImapProviderPresets.QQ.imapHost,
                imapPort = 993,
                useTls = true,
                password = "super-secret-auth-code",
                markReadOnCopy = false,
            )
        ).getOrThrow()

        assertEquals(1L, created.version)
        val encryptedOnDisk = backend.bytes!!
        assertFalse(
            "Plaintext password must NEVER appear on disk",
            String(encryptedOnDisk, StandardCharsets.UTF_8).contains("super-secret-auth-code"),
        )

        // Updating markReadOnCopy bumps version and preserves existing password when omitted
        val updated = store.updateAccount(created.id) { it.copy(markReadOnCopy = true, password = "") }.getOrThrow()
        assertEquals(2L, updated.version)
        assertTrue(updated.markReadOnCopy)
        assertEquals("super-secret-auth-code", updated.password)
        val encryptedV2OnDisk = backend.bytes!!
        assertFalse(
            "Updated ciphertext must also never leak plaintext password",
            String(encryptedV2OnDisk, StandardCharsets.UTF_8).contains("super-secret-auth-code"),
        )
        assertFalse("Fresh GCM encryption must produce distinct envelope bytes", encryptedV2OnDisk.contentEquals(encryptedOnDisk))

        // Reloading with working cipher restores full account
        val reloaded = LocalImapAccountStore(backend, cipher)
        assertNull(reloaded.keystoreError.value)
        assertEquals(1, reloaded.accounts.value.size)
        assertEquals(2L, reloaded.accounts.value[0].version)

        // Fail-closed on Keystore decrypt failure: empty accounts, non-null error, file preserved untouched!
        cipher.failDecrypt = true
        val failedStore = LocalImapAccountStore(backend, cipher)
        assertTrue(failedStore.accounts.value.isEmpty())
        assertNotNull(failedStore.keystoreError.value)
        assertTrue(backend.bytes!!.contentEquals(encryptedV2OnDisk))
    }

    @Test
    fun mimeParserDecodesRfc2047QAndMultipartQuotedPrintableWhileSkippingLargeAttachments() {
        val gbk = Charset.forName("GBK")
        val subjPart1 = Base64.getEncoder().encodeToString("校园统一".toByteArray(gbk))
        val subjPart2 = Base64.getEncoder().encodeToString("身份认证".toByteArray(gbk))
        val htmlB64 = Base64.getEncoder().encodeToString(
            "<html><body><p>Your verification code is <b>591827</b>.</p></body></html>".toByteArray(StandardCharsets.UTF_8)
        )
        val bigAttachment = "A".repeat(300_000)

        val rawEmail = buildString {
            append("From: =?UTF-8?Q?Fy1OTP_Security?= <auth@notify.example.edu.cn>\r\n")
            append("Subject: =?GBK?B?$subjPart1?= =?GBK?B?$subjPart2?=\r\n")
            append("MIME-Version: 1.0\r\n")
            append("Content-Type: multipart/mixed; boundary=\"MIX_BOUND\"\r\n\r\n")
            append("--MIX_BOUND\r\n")
            append("Content-Type: multipart/alternative; boundary=\"ALT_BOUND\"\r\n\r\n")
            append("--ALT_BOUND\r\n")
            append("Content-Type: text/plain; charset=utf-8\r\n")
            append("Content-Transfer-Encoding: quoted-printable\r\n\r\n")
            append("Please view in =\r\nHTML.\r\n")
            append("--ALT_BOUND\r\n")
            append("Content-Type: text/html; charset=utf-8\r\n")
            append("Content-Transfer-Encoding: base64\r\n\r\n")
            append("$htmlB64\r\n")
            append("--ALT_BOUND--\r\n")
            append("--MIX_BOUND\r\n")
            append("Content-Type: application/octet-stream; name=\"blob.bin\"\r\n")
            append("Content-Disposition: attachment; filename=\"blob.bin\"\r\n\r\n")
            append("$bigAttachment\r\n")
            append("--MIX_BOUND--\r\n")
        }.toByteArray(StandardCharsets.ISO_8859_1)

        val parsed = MimeEmailParser.parse(rawEmail)
        assertEquals("校园统一身份认证", parsed.subject)
        assertEquals("Fy1OTP Security", parsed.fromName)
        assertEquals("auth@notify.example.edu.cn", parsed.fromAddress)
        assertEquals("Please view in HTML.", parsed.textBody)
        assertTrue(parsed.htmlBody.contains("591827"))
        assertFalse(parsed.textBody.contains("AAAA"))
        assertFalse(parsed.htmlBody.contains("AAAA"))

        val ext = OtpExtractor.extractEmail(
            sender = parsed.fromAddress,
            senderName = parsed.fromName,
            subject = parsed.subject,
            textBody = parsed.textBody,
            htmlBody = parsed.htmlBody,
        )
        assertTrue(ext.found)
        assertEquals("591827", ext.code)
        assertTrue(ext.autoMarkEligible)

        // Verify unified multi-domain provider presets contract (126/yeah merged under 163; Aliyun personal + enterprise)
        assertEquals("imap.qq.com", ImapProviderPresets.QQ.imapHost)
        assertEquals(993, ImapProviderPresets.QQ.imapPort)
        assertEquals("imap.163.com", ImapProviderPresets.NETEASE_163.effectiveImapHost(0))
        assertEquals("imap.126.com", ImapProviderPresets.NETEASE_163.effectiveImapHost(1))
        assertEquals("imap.yeah.net", ImapProviderPresets.NETEASE_163.effectiveImapHost(2))
        assertTrue(ImapProviderPresets.NETEASE_163.sendImapId)
        assertEquals("imap.feishu.cn", ImapProviderPresets.FEISHU.imapHost)
        assertEquals("imap.aliyun.com", ImapProviderPresets.ALIYUN.effectiveImapHost(0))
        assertEquals("imap.qiye.aliyun.com", ImapProviderPresets.ALIYUN.effectiveImapHost(1))
        assertEquals(ImapProviderPresets.QQ, ImapProviderPresets.guessForEmail("12345@foxmail.com"))
        assertEquals(ImapProviderPresets.NETEASE_163, ImapProviderPresets.guessForEmail("u@yeah.net"))
    }

    @Test
    fun startupCatchupSkipsOldEmailsAndPollingFallbackWorksWithoutIdle() = runBlocking {
        val now = System.currentTimeMillis()
        val mockServer = LoopbackMockImapServer(
            initialInbox = listOf(
                MockImapMessage(
                    uid = 1L,
                    internalDateWallMs = now - 3 * 3600_000L, // 3 hours old -> must NOT be replayed!
                    rawBytes = "From: Old <noreply@old.example.com>\r\nSubject: Old\r\n\r\nYour verification code is 111111.\r\n"
                        .toByteArray(StandardCharsets.UTF_8),
                ),
                MockImapMessage(
                    uid = 2L,
                    internalDateWallMs = now - 20_000L, // 20s old -> within 2-minute startup catchup!
                    rawBytes = "From: Recent <noreply@recent.example.com>\r\nSubject: Recent\r\n\r\nYour verification code is 222333.\r\n"
                        .toByteArray(StandardCharsets.UTF_8),
                ),
            ),
            advertiseIdle = false, // Force polling fallback mode!
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = LocalImapAccountStore(InMemoryImapBackend(), TestAesGcmCipher())
            val acc = store.upsertAccount(
                LocalImapAccountConfig(
                    id = "acc-poll",
                    name = "Poll Mail",
                    provider = "custom",
                    email = "poll@example.com",
                    imapHost = "127.0.0.1",
                    imapPort = mockServer.port,
                    useTls = false,
                    password = "pw",
                )
            ).getOrThrow()

            val extracted = CopyOnWriteArrayList<IncomingOtp>()
            val manager = LocalImapManager(
                accountStore = store,
                onOtpExtracted = { extracted.add(it) },
                scope = scope,
                tuning = LocalImapWorkerTuning(
                    pollFallbackIntervalMs = 150L,
                    initialBackoffMs = 50L,
                    backoffJitterMaxMs = 0L,
                ),
            )
            try {
                waitUntil { manager.statusOf(acc.id).state == ImapWorkerState.POLLING && extracted.size == 1 }
                assertEquals("222333", extracted[0].code)
                assertEquals("polling", manager.statusOf(acc.id).mode)

                // Push new message while polling; must arrive on next poll tick without replaying UID 1 or 2!
                mockServer.pushInboxMessage(
                    MockImapMessage(
                        uid = 3L,
                        internalDateWallMs = System.currentTimeMillis(),
                        rawBytes = "From: Stripe <auth@stripe.com>\r\nSubject: Login\r\n\r\nYour verification code is 445566.\r\n"
                            .toByteArray(StandardCharsets.UTF_8),
                    )
                )
                waitUntil { extracted.size == 2 }
                assertEquals("445566", extracted[1].code)
                assertTrue(extracted.none { it.code == "111111" })
            } finally {
                manager.stopAndJoin()
            }
        } finally {
            scope.cancel()
            mockServer.close()
        }
    }

    @Test
    fun directImapClientWaitsForGreetingUsesLiteralLoginSendsImapIdAndParsesGb18030OverRealTcp() = runBlocking {
        val gb18030 = Charset.forName("GB18030")
        val trickyPass = "pw\"with\\slash中文"
        val mockServer = LoopbackMockImapServer(
            greetingDelayMs = 60L,
            advertiseIdle = true,
            expectedPassword = trickyPass,
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val backend = InMemoryImapBackend()
            val store = LocalImapAccountStore(backend, TestAesGcmCipher())
            val account = store.upsertAccount(
                LocalImapAccountConfig(
                    id = "acc-gb",
                    name = "163 邮箱",
                    provider = "163",
                    email = "tester@163.com",
                    imapHost = "127.0.0.1",
                    imapPort = mockServer.port,
                    useTls = false,
                    password = trickyPass,
                    sendImapId = true,
                    markReadOnCopy = false,
                )
            ).getOrThrow()

            val extracted = CopyOnWriteArrayList<IncomingOtp>()
            val manager = LocalImapManager(
                accountStore = store,
                onOtpExtracted = { extracted.add(it) },
                scope = scope,
                tuning = LocalImapWorkerTuning(
                    idleSegmentTimeoutMs = 250L, // Fast timer renewal to test tail-repeat guard!
                    idleDoneTimeoutMs = 3_000L,
                    initialBackoffMs = 100L,
                    backoffJitterMaxMs = 0L,
                ),
            )
            try {
                // Verify testConnection uses EXAMINE and passes strict greeting + literal login + ID
                val testRes = manager.testConnection(account)
                assertTrue("testConnection should succeed: $testRes", testRes.isSuccess)
                assertFalse("Client sent bytes before server * OK greeting!", mockServer.prematureBytesBeforeGreeting.get())
                assertTrue("Synchronizing literal LOGIN was expected for quote/backslash/non-ASCII password", mockServer.sawLiteralLogin.get())
                assertTrue("RFC 2971 ID must be sent before SELECT/EXAMINE", mockServer.sawImapIdBeforeSelect.get())

                waitUntil { manager.statusOf(account.id).state == ImapWorkerState.IDLE }

                // Push GB18030 message with embedded `A001 OK` and `* 99 EXISTS` inside literal body!
                val gbEmail = buildString {
                    append("From: Cloudflare <no-reply@notify.cloudflare.com>\r\n")
                    append("Subject: =?GB18030?B?")
                    append(Base64.getEncoder().encodeToString("安全验证码".toByteArray(gb18030)))
                    append("?=\r\n")
                    append("Content-Type: text/plain; charset=gb18030\r\n\r\n")
                    append("您的登录验证码是 739104，5分钟内有效。\r\n")
                    append("* 99 EXISTS\r\n")
                    append("A001 OK FETCH completed\r\n")
                }.toByteArray(gb18030)

                mockServer.pushInboxMessage(
                    MockImapMessage(
                        uid = 42L,
                        internalDateWallMs = System.currentTimeMillis(),
                        rawBytes = gbEmail,
                    )
                )

                waitUntil { extracted.size == 1 }
                assertEquals("739104", extracted[0].code)
                assertEquals("Cloudflare", extracted[0].issuer)
                assertEquals(IncomingOtpSource.LOCAL_IMAP, extracted[0].source)
                assertTrue(extracted[0].localImapRef!!.autoMarkEligible)
                assertTrue(mockServer.usedExamine.get())
                assertFalse(mockServer.usedSelectRw.get())
                assertTrue(mockServer.usedPeek.get())
                assertFalse(mockServer.usedNonPeek.get())

                // Wait for at least two periodic IDLE timer renewals (250ms each) while server returns
                // tail-repeat UID 42 on `UID FETCH 43:*` -> MUST produce ZERO duplicates AND MUST NOT attach BODY.PEEK!
                val beforeRenewFetchCount = mockServer.recordedFetchCommands.size
                waitUntil {
                    mockServer.recordedFetchCommands.size >= beforeRenewFetchCount + 2
                }
                assertEquals("RFC 3501 (lastUid+1):* tail repeat must produce zero duplicate OTPs", 1, extracted.size)
                val timerFetches = mockServer.recordedFetchCommands.drop(beforeRenewFetchCount)
                assertTrue(
                    "Periodic timer renewal MUST NOT attach inline BODY.PEEK: $timerFetches",
                    timerFetches.all { cmd -> !cmd.contains("BODY.PEEK", ignoreCase = true) },
                )

                // Verify framing stayed completely synced by delivering a second OTP right after!
                val secondEmail = "From: GitHub <noreply@github.com>\r\nSubject: Verify\r\n\r\nYour verification code is 812345.\r\n"
                    .toByteArray(StandardCharsets.UTF_8)
                mockServer.pushInboxMessage(
                    MockImapMessage(uid = 43L, internalDateWallMs = System.currentTimeMillis(), rawBytes = secondEmail)
                )
                waitUntil { extracted.size == 2 }
                assertEquals("812345", extracted[1].code)
            } finally {
                manager.stopAndJoin()
            }
        } finally {
            scope.cancel()
            mockServer.close()
        }
    }

    @Test
    fun uidValidityChangeResetsCursorAndBlocksStaleMarkReadWhileToggleSwitchesExamineToSelect() = runBlocking {
        val mockServer = LoopbackMockImapServer(advertiseIdle = true)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = LocalImapAccountStore(InMemoryImapBackend(), TestAesGcmCipher())
            val accV1 = store.upsertAccount(
                LocalImapAccountConfig(
                    id = "acc-mark",
                    name = "Test Mail",
                    provider = "custom",
                    email = "a@example.com",
                    imapHost = "127.0.0.1",
                    imapPort = mockServer.port,
                    useTls = false,
                    password = "pw",
                    markReadOnCopy = false,
                )
            ).getOrThrow()
            assertEquals(1L, accV1.version)

            val extracted = CopyOnWriteArrayList<IncomingOtp>()
            val manager = LocalImapManager(
                accountStore = store,
                onOtpExtracted = { extracted.add(it) },
                scope = scope,
                tuning = LocalImapWorkerTuning(
                    idleSegmentTimeoutMs = 30_000L,
                    idleDoneTimeoutMs = 3_000L,
                    initialBackoffMs = 100L,
                    backoffJitterMaxMs = 0L,
                ),
            )
            try {
                waitUntil { manager.statusOf(accV1.id).state == ImapWorkerState.IDLE }
                assertTrue(mockServer.usedExamine.get())
                assertFalse(mockServer.usedSelectRw.get())

                // Push UID 10 under v1 (markReadOnCopy = false)
                mockServer.pushInboxMessage(
                    MockImapMessage(
                        uid = 10L,
                        internalDateWallMs = System.currentTimeMillis(),
                        rawBytes = "From: Linear <auth@linear.app>\r\nSubject: Sign in\r\n\r\nYour login code is 123456.\r\n"
                            .toByteArray(StandardCharsets.UTF_8),
                    )
                )
                waitUntil { extracted.size == 1 }
                val v1Ref = extracted[0].localImapRef!!
                assertEquals(1L, v1Ref.accountVersion)
                assertFalse("markReadOnCopy=false must reject enqueueMarkRead", manager.enqueueMarkRead(v1Ref))

                // Toggle markReadOnCopy -> true: bumps version 1 -> 2 and switches EXAMINE -> SELECT!
                val accV2 = store.updateAccount(accV1.id) { it.copy(markReadOnCopy = true) }.getOrThrow()
                assertEquals(2L, accV2.version)
                waitUntil { mockServer.usedSelectRw.get() && manager.statusOf(accV1.id).state == ImapWorkerState.IDLE }

                // Stale v1 ref MUST be rejected even after markReadOnCopy turned ON!
                assertFalse("Stale accountVersion=1 ref must be rejected", manager.enqueueMarkRead(v1Ref))

                // Push promo-disqualified email (autoMarkEligible == false) -> MUST NOT trigger UID STORE!
                mockServer.pushInboxMessage(
                    MockImapMessage(
                        uid = 11L,
                        internalDateWallMs = System.currentTimeMillis(),
                        rawBytes = "From: Deals <deals@shop.example.com>\r\nSubject: Sale\r\n\r\nYour verification code is 223344. Use this promo code at checkout!\r\n"
                            .toByteArray(StandardCharsets.UTF_8),
                    )
                )
                waitUntil { extracted.size == 2 }
                val promoRef = extracted[1].localImapRef!!
                assertFalse(promoRef.autoMarkEligible)
                assertFalse("Non-eligible promo ref must NOT enqueue mark-read", manager.enqueueMarkRead(promoRef))

                // Push authentic OTP email UID 12 under UIDVALIDITY=1001 -> mark-read succeeds!
                mockServer.pushInboxMessage(
                    MockImapMessage(
                        uid = 12L,
                        internalDateWallMs = System.currentTimeMillis(),
                        rawBytes = "From: GitHub <noreply@github.com>\r\nSubject: Verify\r\n\r\nYour verification code is 654321.\r\n"
                            .toByteArray(StandardCharsets.UTF_8),
                    )
                )
                waitUntil { extracted.size == 3 }
                val validRef = extracted[2].localImapRef!!
                assertTrue(validRef.autoMarkEligible)
                assertEquals(2L, validRef.accountVersion)
                assertEquals(1001L, validRef.uidValidity)
                assertTrue(manager.enqueueMarkRead(validRef))
                waitUntil { mockServer.storedSeenUids.contains(12L) }
                assertEquals(listOf(12L), mockServer.storedSeenUids.toList())

                // Now simulate UIDVALIDITY change (1001 -> 2002) reusing UID 10 for a brand-new email!
                mockServer.resetInboxWithNewUidValidity(
                    newUidValidity = 2002L,
                    newMessages = listOf(
                        MockImapMessage(
                            uid = 10L,
                            internalDateWallMs = System.currentTimeMillis(),
                            rawBytes = "From: Stripe <auth@stripe.com>\r\nSubject: Security\r\n\r\nYour verification code is 556677.\r\n"
                                .toByteArray(StandardCharsets.UTF_8),
                        )
                    ),
                )
                waitUntil { extracted.size == 4 && manager.statusOf(accV1.id).state == ImapWorkerState.IDLE }
                assertEquals("556677", extracted[3].code)
                assertEquals(2002L, extracted[3].localImapRef!!.uidValidity)

                // Attempt stale UIDVALIDITY=1001 mark-read for UID 10 (with current accountVersion=2!) -> MUST BE BLOCKED!
                val staleUidValidityRef = LocalImapMailRef(
                    accountId = accV1.id,
                    accountVersion = 2L,
                    mailbox = "INBOX",
                    uidValidity = 1001L,
                    uid = 10L,
                    autoMarkEligible = true,
                )
                assertTrue(manager.enqueueMarkRead(staleUidValidityRef))
                // Wait briefly and verify UID 10 was NEVER marked \Seen!
                delay(200L)
                assertFalse(
                    "Stale UIDVALIDITY=1001 must NEVER execute UID STORE on UIDVALIDITY=2002 mailbox",
                    mockServer.storedSeenUids.contains(10L),
                )

                // Fresh UIDVALIDITY=2002 ref for UID 10 DOES succeed!
                assertTrue(manager.enqueueMarkRead(extracted[3].localImapRef!!))
                waitUntil { mockServer.storedSeenUids.contains(10L) }
            } finally {
                manager.stopAndJoin()
            }
        } finally {
            scope.cancel()
            mockServer.close()
        }
    }

    @Test
    fun authErrorHaltsReconnectStormUntilManualRetryAndSingleSocketSpamMonitoringWorks() = runBlocking {
        val mockServer = LoopbackMockImapServer(
            advertiseIdle = true,
            enableJunk = true,
            rejectAuth = true,
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = LocalImapAccountStore(InMemoryImapBackend(), TestAesGcmCipher())
            val acc = store.upsertAccount(
                LocalImapAccountConfig(
                    id = "acc-auth",
                    name = "Work Mail",
                    provider = "custom",
                    email = "work@example.com",
                    imapHost = "127.0.0.1",
                    imapPort = mockServer.port,
                    useTls = false,
                    password = "pw",
                    monitorSpam = true,
                )
            ).getOrThrow()

            val extracted = CopyOnWriteArrayList<IncomingOtp>()
            val manager = LocalImapManager(
                accountStore = store,
                onOtpExtracted = { extracted.add(it) },
                scope = scope,
                tuning = LocalImapWorkerTuning(
                    idleSegmentTimeoutMs = 200L,
                    spamCheckIntervalMs = 50L,
                    initialBackoffMs = 50L,
                    backoffJitterMaxMs = 0L,
                ),
            )
            try {
                waitUntil { manager.statusOf(acc.id).state == ImapWorkerState.AUTH_ERROR }
                val connsAtHalt = mockServer.connectionCount.get()
                delay(250L)
                assertEquals(
                    "AUTH_ERROR must halt reconnect storms until user edit or manual checkNow",
                    connsAtHalt,
                    mockServer.connectionCount.get(),
                )

                // Fix server auth, queue a spam OTP, and trigger manual retry
                mockServer.failAuthNow = false
                mockServer.pushJunkMessage(
                    MockImapMessage(
                        uid = 77L,
                        internalDateWallMs = System.currentTimeMillis(),
                        rawBytes = "From: Discord <noreply@discord.com>\r\nSubject: Verify\r\n\r\nYour verification code is 908172.\r\n"
                            .toByteArray(StandardCharsets.UTF_8),
                    )
                )
                assertTrue(manager.checkNow(acc.id))

                waitUntil { extracted.size == 1 && manager.statusOf(acc.id).state == ImapWorkerState.IDLE }
                assertEquals("908172", extracted[0].code)
                assertTrue(extracted[0].fromSpam)
                assertTrue(extracted[0].sourceLabel.contains("垃圾箱"))
                assertEquals(
                    "Optional spam monitoring must strictly use 1 IMAP socket total",
                    1,
                    mockServer.maxConcurrentConnections.get(),
                )
            } finally {
                manager.stopAndJoin()
            }
        } finally {
            scope.cancel()
            mockServer.close()
        }
    }

    @Test
    fun coexistenceControllerPreventsDozeFailoverFalseTriggerAndStabilizesReconnect() = runBlocking {
        val mockServer = LoopbackMockImapServer(advertiseIdle = true)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val clock = FakeImapClock(elapsedMs = 10_000L)
            val store = LocalImapAccountStore(InMemoryImapBackend(), TestAesGcmCipher())
            val acc = store.upsertAccount(
                LocalImapAccountConfig(
                    id = "acc-coex",
                    name = "QQ",
                    provider = "qq",
                    email = "u@qq.com",
                    imapHost = "127.0.0.1",
                    imapPort = mockServer.port,
                    useTls = false,
                    password = "pw",
                )
            ).getOrThrow()

            val manager = LocalImapManager(
                accountStore = store,
                onOtpExtracted = {},
                scope = scope,
                clock = clock,
                startPaused = true,
                tuning = LocalImapWorkerTuning(initialBackoffMs = 100L, backoffJitterMaxMs = 0L),
            )

            val modeFlow = MutableStateFlow(LocalImapCoexistenceMode.AUTO_PAUSE_WHEN_SERVER_CONNECTED)
            val hasPairedFlow = MutableStateFlow(true)
            val serverStateFlow = MutableStateFlow(ServerSyncConnectionState.CONNECTED)
            val disconnectedSinceFlow = MutableStateFlow<Long?>(null)
            val serverProbeReachable = AtomicBoolean(true)
            val probeCalls = AtomicInteger(0)

            val controller = LocalImapCoexistenceController(
                localImapManager = manager,
                coexistenceModeFlow = modeFlow,
                hasPairedServerFlow = hasPairedFlow,
                serverConnectionStateFlow = serverStateFlow,
                serverDisconnectedSinceElapsedMsFlow = disconnectedSinceFlow,
                probeServerReachable = {
                    probeCalls.incrementAndGet()
                    serverProbeReachable.get()
                },
                scope = scope,
                clock = clock,
                serverConnectedStabilizeMs = 10_000L,
                failoverDisconnectThresholdMs = 35_000L,
                failoverReprobeIntervalMs = 60_000L,
                autoStart = false,
            )

            try {
                // 1. Server connected -> local IMAP paused (`PAUSED_BY_SERVER`)
                val s0 = controller.evaluateNow()
                assertEquals(CoexistenceDecision.PAUSED_BY_SERVER, s0.decision)
                assertFalse(s0.localImapActive)
                assertEquals(ImapWorkerState.PAUSED_BY_SERVER, manager.statusOf(acc.id).state)
                assertEquals(0, mockServer.connectionCount.get())

                // 2. Doze sleep simulation: server WS drops & elapsedRealtime jumps +120s,
                //    but fresh /api/v1/health probe still returns TRUE -> MUST NOT start failover!
                serverStateFlow.value = ServerSyncConnectionState.DISCONNECTED
                disconnectedSinceFlow.value = clock.elapsedMs
                clock.advanceMs(120_000L) // +120s Doze sleep jump!
                serverProbeReachable.set(true)

                val sDoze = controller.evaluateNow()
                assertEquals(1, probeCalls.get())
                assertEquals(CoexistenceDecision.PAUSED_BY_SERVER, sDoze.decision)
                assertFalse("Doze sleep with reachable server MUST NOT fail over to local IMAP", sDoze.localImapActive)
                assertEquals(ImapWorkerState.PAUSED_BY_SERVER, manager.statusOf(acc.id).state)
                assertEquals(0, mockServer.connectionCount.get())

                // 3. Server genuinely goes unreachable -> probe returns FALSE after >=35s -> smooth failover!
                serverProbeReachable.set(false)
                val sFailover = controller.evaluateNow()
                assertEquals(CoexistenceDecision.RUNNING_FAILOVER, sFailover.decision)
                assertTrue(sFailover.localImapActive)
                assertTrue(sFailover.failoverActive)
                waitUntil { manager.statusOf(acc.id).state == ImapWorkerState.IDLE }

                // 4. Network topology change resets active TCP socket immediately and recovers!
                val connsBeforeSwitch = mockServer.connectionCount.get()
                controller.onNetworkTopologyChanged()
                waitUntil {
                    mockServer.connectionCount.get() > connsBeforeSwitch &&
                        manager.statusOf(acc.id).state == ImapWorkerState.IDLE
                }

                // 5. Server reconnects -> enforce 10s stabilization hysteresis before pausing local IMAP!
                serverStateFlow.value = ServerSyncConnectionState.CONNECTED
                disconnectedSinceFlow.value = null
                val sReconnect0 = controller.evaluateNow()
                assertTrue("Must remain active during 10s stabilization window", sReconnect0.localImapActive)

                clock.advanceMs(5_000L) // Only 5s connected (<10s)
                val sReconnect5 = controller.evaluateNow()
                assertTrue("Must still remain active at 5s (<10s)", sReconnect5.localImapActive)

                // Brief flap resets stabilization timer!
                serverStateFlow.value = ServerSyncConnectionState.DISCONNECTED
                disconnectedSinceFlow.value = clock.elapsedMs
                controller.evaluateNow()
                serverStateFlow.value = ServerSyncConnectionState.CONNECTED
                disconnectedSinceFlow.value = null
                controller.evaluateNow()

                clock.advanceMs(9_000L) // 9s since post-flap reconnect (<10s)
                assertTrue(controller.evaluateNow().localImapActive)

                clock.advanceMs(1_000L) // Reaches 10s continuous CONNECTED!
                val sStabilized = controller.evaluateNow()
                assertEquals(CoexistenceDecision.PAUSED_BY_SERVER, sStabilized.decision)
                assertFalse(sStabilized.localImapActive)
                assertEquals(ImapWorkerState.PAUSED_BY_SERVER, manager.statusOf(acc.id).state)

                // 6. Unpaired standalone mode immediately activates local IMAP; SERVER_ONLY pauses; ALWAYS_LOCAL runs!
                hasPairedFlow.value = false
                val sStandalone = controller.evaluateNow()
                assertEquals(CoexistenceDecision.RUNNING_STANDALONE, sStandalone.decision)
                assertTrue(sStandalone.localImapActive)
                waitUntil { manager.statusOf(acc.id).state == ImapWorkerState.IDLE }

                modeFlow.value = LocalImapCoexistenceMode.SERVER_ONLY
                val sServerOnly = controller.evaluateNow()
                assertEquals(CoexistenceDecision.DISABLED_SERVER_ONLY, sServerOnly.decision)
                assertFalse(sServerOnly.localImapActive)

                hasPairedFlow.value = true
                serverStateFlow.value = ServerSyncConnectionState.CONNECTED
                modeFlow.value = LocalImapCoexistenceMode.ALWAYS_LOCAL
                val sAlways = controller.evaluateNow()
                assertEquals(CoexistenceDecision.RUNNING_ALWAYS_LOCAL, sAlways.decision)
                assertTrue(sAlways.localImapActive)
                waitUntil { manager.statusOf(acc.id).state == ImapWorkerState.IDLE }
            } finally {
                controller.stop()
                manager.stopAndJoin()
            }
        } finally {
            scope.cancel()
            mockServer.close()
        }
    }

    @Test
    fun inboxArrivalDuringSpamCheckIsDeliveredImmediatelyWithoutWaitingForIdleTimeout() = runBlocking {
        val now = System.currentTimeMillis()
        val mockServer = LoopbackMockImapServer(
            initialInbox = listOf(
                MockImapMessage(
                    uid = 1L,
                    internalDateWallMs = now - 3 * 3600_000L,
                    rawBytes = "From: Old <old@example.com>\r\nSubject: Old\r\n\r\nYour verification code is 100001.\r\n"
                        .toByteArray(StandardCharsets.UTF_8),
                )
            ),
            initialJunk = listOf(
                MockImapMessage(
                    uid = 50L,
                    internalDateWallMs = now - 3 * 3600_000L,
                    rawBytes = "From: OldSpam <spam@example.com>\r\nSubject: Old\r\n\r\nYour verification code is 100002.\r\n"
                        .toByteArray(StandardCharsets.UTF_8),
                )
            ),
            advertiseIdle = true,
            enableJunk = true,
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = LocalImapAccountStore(InMemoryImapBackend(), TestAesGcmCipher())
            val acc = store.upsertAccount(
                LocalImapAccountConfig(
                    id = "acc-spam-race",
                    name = "Race Mail",
                    provider = "custom",
                    email = "race@example.com",
                    imapHost = "127.0.0.1",
                    imapPort = mockServer.port,
                    useTls = false,
                    password = "pw",
                    monitorSpam = true,
                )
            ).getOrThrow()

            val extracted = CopyOnWriteArrayList<IncomingOtp>()
            val manager = LocalImapManager(
                accountStore = store,
                onOtpExtracted = { extracted.add(it) },
                scope = scope,
                tuning = LocalImapWorkerTuning(
                    idleSegmentTimeoutMs = 30_000L, // Very long IDLE timeout so any missed INBOX email would fail!
                    idleDoneTimeoutMs = 3_000L,
                    spamCheckIntervalMs = 0L,
                    initialBackoffMs = 50L,
                    backoffJitterMaxMs = 0L,
                ),
            )
            try {
                waitUntil { manager.statusOf(acc.id).state == ImapWorkerState.IDLE }

                // Queue a Junk email AND inject an INBOX email right while the connection selects Junk!
                val injected = AtomicBoolean(false)
                mockServer.onJunkSelected = {
                    if (injected.compareAndSet(false, true)) {
                        mockServer.pushInboxMessage(
                            MockImapMessage(
                                uid = 2L,
                                internalDateWallMs = System.currentTimeMillis(),
                                rawBytes = "From: Cloudflare <no-reply@cloudflare.com>\r\nSubject: Verify\r\n\r\nYour verification code is 617283.\r\n"
                                    .toByteArray(StandardCharsets.UTF_8),
                            )
                        )
                    }
                }
                mockServer.pushJunkMessage(
                    MockImapMessage(
                        uid = 51L,
                        internalDateWallMs = System.currentTimeMillis(),
                        rawBytes = "From: Promo <noreply@service.example.com>\r\nSubject: Code\r\n\r\nYour verification code is 918273.\r\n"
                            .toByteArray(StandardCharsets.UTF_8),
                    )
                )

                // Wake IDLE via checkNow -> triggers single-connection Spam check -> restores INBOX
                assertTrue(manager.checkNow(acc.id))

                // Both the Spam OTP AND the INBOX OTP that arrived during Spam selection must arrive within 3s!
                waitUntil(timeoutMs = 3_000L) {
                    extracted.any { it.code == "918273" && it.fromSpam } &&
                        extracted.any { it.code == "617283" && !it.fromSpam }
                }
            } finally {
                manager.stopAndJoin()
            }
        } finally {
            scope.cancel()
            mockServer.close()
        }
    }

    @Test
    fun coexistenceControllerSkipsHealthProbesWhenNoLocalImapAccountEnabled() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val clock = FakeImapClock(elapsedMs = 10_000L)
            val store = LocalImapAccountStore(InMemoryImapBackend(), TestAesGcmCipher())
            val manager = LocalImapManager(
                accountStore = store,
                onOtpExtracted = {},
                scope = scope,
                clock = clock,
                startPaused = true,
            )

            val modeFlow = MutableStateFlow(LocalImapCoexistenceMode.AUTO_PAUSE_WHEN_SERVER_CONNECTED)
            val hasPairedFlow = MutableStateFlow(true)
            val serverStateFlow = MutableStateFlow(ServerSyncConnectionState.DISCONNECTED)
            val disconnectedSinceFlow = MutableStateFlow<Long?>(10_000L)
            val hasEnabledImapFlow = MutableStateFlow(false)
            val probeCalls = AtomicInteger(0)

            val controller = LocalImapCoexistenceController(
                localImapManager = manager,
                coexistenceModeFlow = modeFlow,
                hasPairedServerFlow = hasPairedFlow,
                serverConnectionStateFlow = serverStateFlow,
                serverDisconnectedSinceElapsedMsFlow = disconnectedSinceFlow,
                probeServerReachable = {
                    probeCalls.incrementAndGet()
                    true
                },
                scope = scope,
                clock = clock,
                serverConnectedStabilizeMs = 10_000L,
                failoverDisconnectThresholdMs = 35_000L,
                failoverReprobeIntervalMs = 50L,
                hasEnabledLocalImapFlow = hasEnabledImapFlow,
                autoStart = false,
            )

            try {
                // Advance well past 35s threshold while no local IMAP account is enabled -> ZERO probes!
                clock.advanceMs(120_000L)
                val sDisabled = controller.evaluateNow()
                assertFalse(sDisabled.localImapActive)
                assertEquals(0, probeCalls.get())

                // Wait briefly to confirm no 50ms reprobe timer was scheduled
                delay(150L)
                assertEquals(
                    "Zero /api/v1/health probes must occur when hasEnabledLocalImapFlow is false",
                    0,
                    probeCalls.get(),
                )

                // Once user enables a local IMAP account, normal failover health probe resumes cleanly
                hasEnabledImapFlow.value = true
                controller.evaluateNow()
                assertEquals(1, probeCalls.get())
            } finally {
                controller.stop()
                manager.stopAndJoin()
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun coexistenceControllerResumesLocalImapAfterStopAndExternalPause() = runBlocking {
        val mockServer = LoopbackMockImapServer(advertiseIdle = true)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val clock = FakeImapClock(elapsedMs = 10_000L)
            val store = LocalImapAccountStore(InMemoryImapBackend(), TestAesGcmCipher())
            val acc = store.upsertAccount(
                LocalImapAccountConfig(
                    id = "acc-stop-resume",
                    name = "Standalone Mail",
                    provider = "custom",
                    email = "stand@example.com",
                    imapHost = "127.0.0.1",
                    imapPort = mockServer.port,
                    useTls = false,
                    password = "pw",
                )
            ).getOrThrow()

            val manager = LocalImapManager(
                accountStore = store,
                onOtpExtracted = {},
                scope = scope,
                clock = clock,
                startPaused = true,
                tuning = LocalImapWorkerTuning(initialBackoffMs = 50L, backoffJitterMaxMs = 0L),
            )

            val modeFlow = MutableStateFlow(LocalImapCoexistenceMode.AUTO_PAUSE_WHEN_SERVER_CONNECTED)
            val hasPairedFlow = MutableStateFlow(false)
            val serverStateFlow = MutableStateFlow(ServerSyncConnectionState.DISCONNECTED)
            val disconnectedSinceFlow = MutableStateFlow<Long?>(null)
            val hasEnabledImapFlow = MutableStateFlow(true)

            val controller = LocalImapCoexistenceController(
                localImapManager = manager,
                coexistenceModeFlow = modeFlow,
                hasPairedServerFlow = hasPairedFlow,
                serverConnectionStateFlow = serverStateFlow,
                serverDisconnectedSinceElapsedMsFlow = disconnectedSinceFlow,
                probeServerReachable = { false },
                scope = scope,
                clock = clock,
                hasEnabledLocalImapFlow = hasEnabledImapFlow,
                autoStart = false,
            )

            try {
                // 1. Standalone active -> reaches IDLE
                controller.start()
                val s1 = controller.evaluateNow()
                assertEquals(CoexistenceDecision.RUNNING_STANDALONE, s1.decision)
                assertTrue(s1.localImapActive)
                assertFalse(manager.isPausedByServer)
                waitUntil { manager.statusOf(acc.id).state == ImapWorkerState.IDLE }

                // 2. User taps "暂停监听": stops controller & externally pauses manager
                controller.stop()
                manager.setPausedByServerAndAwait(true)
                assertTrue(manager.isPausedByServer)
                assertEquals(ImapWorkerState.PAUSED_BY_SERVER, manager.statusOf(acc.id).state)

                // 3. User re-enables monitoring: start() + evaluateNow() MUST unpause & resume IDLE cleanly!
                controller.start()
                val s2 = controller.evaluateNow()
                assertEquals(CoexistenceDecision.RUNNING_STANDALONE, s2.decision)
                assertTrue(s2.localImapActive)
                assertFalse(manager.isPausedByServer)
                waitUntil { manager.statusOf(acc.id).state == ImapWorkerState.IDLE }
            } finally {
                controller.stop()
                manager.stopAndJoin()
            }
        } finally {
            scope.cancel()
            mockServer.close()
        }
    }

    @Test
    fun concurrentMultiAccountStartupPreservesAuthErrorAndIdleStatusesAtomically() = runBlocking {
        val authFailServer = LoopbackMockImapServer(rejectAuth = true, advertiseIdle = true)
        val healthyServerA = LoopbackMockImapServer(advertiseIdle = true)
        val healthyServerB = LoopbackMockImapServer(advertiseIdle = true)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = LocalImapAccountStore(InMemoryImapBackend(), TestAesGcmCipher())
            val authFailAcc = store.upsertAccount(
                LocalImapAccountConfig(
                    id = "acc-multi-authfail",
                    name = "Bad Creds Mail",
                    provider = "custom",
                    email = "bad@example.com",
                    imapHost = "127.0.0.1",
                    imapPort = authFailServer.port,
                    useTls = false,
                    password = "wrong",
                    enabled = true,
                )
            ).getOrThrow()
            val healthyAccA = store.upsertAccount(
                LocalImapAccountConfig(
                    id = "acc-multi-idle-a",
                    name = "Healthy Mail A",
                    provider = "custom",
                    email = "good-a@example.com",
                    imapHost = "127.0.0.1",
                    imapPort = healthyServerA.port,
                    useTls = false,
                    password = "pw",
                    enabled = true,
                )
            ).getOrThrow()
            val disabledAcc = store.upsertAccount(
                LocalImapAccountConfig(
                    id = "acc-multi-disabled",
                    name = "Disabled Mail",
                    provider = "custom",
                    email = "off@example.com",
                    imapHost = "127.0.0.1",
                    imapPort = healthyServerA.port,
                    useTls = false,
                    password = "pw",
                    enabled = false,
                )
            ).getOrThrow()

            // Start manager paused, then flip paused -> false so all enabled accounts launch concurrently
            // inside one reconcileNow() call!
            val manager = LocalImapManager(
                accountStore = store,
                onOtpExtracted = {},
                scope = scope,
                startPaused = true,
                tuning = LocalImapWorkerTuning(initialBackoffMs = 50L, backoffJitterMaxMs = 0L),
            )
            try {
                manager.setPausedByServerAndAwait(false)

                waitUntil {
                    manager.statusOf(authFailAcc.id).state == ImapWorkerState.AUTH_ERROR &&
                        manager.statusOf(healthyAccA.id).state == ImapWorkerState.IDLE &&
                        manager.statusOf(disabledAcc.id).state == ImapWorkerState.DISABLED
                }

                // Dynamically add a 3rd active account while the first two are already in AUTH_ERROR / IDLE;
                // reconcileNow() MUST preserve existing live statuses and never clobber them back to CONNECTING!
                val healthyAccB = store.upsertAccount(
                    LocalImapAccountConfig(
                        id = "acc-multi-idle-b",
                        name = "Healthy Mail B",
                        provider = "custom",
                        email = "good-b@example.com",
                        imapHost = "127.0.0.1",
                        imapPort = healthyServerB.port,
                        useTls = false,
                        password = "pw",
                        enabled = true,
                    )
                ).getOrThrow()

                waitUntil { manager.statusOf(healthyAccB.id).state == ImapWorkerState.IDLE }
                // Confirm stability across settling window
                delay(120L)
                assertEquals(ImapWorkerState.AUTH_ERROR, manager.statusOf(authFailAcc.id).state)
                assertEquals(ImapWorkerState.IDLE, manager.statusOf(healthyAccA.id).state)
                assertEquals(ImapWorkerState.IDLE, manager.statusOf(healthyAccB.id).state)
                assertEquals(ImapWorkerState.DISABLED, manager.statusOf(disabledAcc.id).state)
            } finally {
                manager.stopAndJoin()
            }
        } finally {
            scope.cancel()
            authFailServer.close()
            healthyServerA.close()
            healthyServerB.close()
        }
    }

    @Test
    fun routineIdleEofSilentlyFastReconnectsResetsBackoffAndSurfacesConsecutiveFailureHonestly() = runBlocking {
        val mockServer = LoopbackMockImapServer(advertiseIdle = true)
        val clock = FakeImapClock()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val received = CopyOnWriteArrayList<IncomingOtp>()
        try {
            val store = LocalImapAccountStore(InMemoryImapBackend(), TestAesGcmCipher())
            val acc = store.upsertAccount(
                LocalImapAccountConfig(
                    id = "acc-eof-silent",
                    name = "QQ Silent EOF",
                    provider = "qq",
                    email = "u@qq.com",
                    imapHost = "127.0.0.1",
                    imapPort = mockServer.port,
                    useTls = false,
                    password = "pw",
                    enabled = true,
                )
            ).getOrThrow()

            val observedStates = CopyOnWriteArrayList<com.fy1ng.fy1otp.core.LocalImapAccountStatus>()
            val manager = LocalImapManager(
                accountStore = store,
                onOtpExtracted = { received.add(it) },
                scope = scope,
                clock = clock,
                tuning = LocalImapWorkerTuning(
                    initialBackoffMs = 150L,
                    maxBackoffMs = 1_000L,
                    backoffJitterMaxMs = 0L,
                    healthySessionThresholdMs = 30_000L,
                    silentReconnectDelayMs = 25L,
                    silentReconnectJitterMaxMs = 0L,
                    silentReconnectGraceMs = 1_500L,
                ),
            )
            val collectJob = scope.launch {
                manager.statuses.collect { map ->
                    map[acc.id]?.let { observedStates.add(it) }
                }
            }
            try {
                waitUntil { mockServer.hasActiveIdleSocket() && manager.statusOf(acc.id).state == ImapWorkerState.IDLE }

                // 1. Two consecutive healthy-session EOF cycles: advance clock past 30s threshold each time,
                // drop TCP socket, verify fast silent reconnect with ZERO RECONNECTING / error flashes.
                for (cycle in 1..2) {
                    clock.advanceMs(35_000L)
                    observedStates.clear()
                    val beforeConns = mockServer.connectionCount.get()
                    mockServer.dropAllActiveConnections()
                    waitUntil(timeoutMs = 2_000L) {
                        mockServer.connectionCount.get() > beforeConns &&
                            mockServer.hasActiveIdleSocket() &&
                            manager.statusOf(acc.id).state == ImapWorkerState.IDLE
                    }
                    assertTrue(
                        "cycle $cycle should silently reconnect without flashing RECONNECTING: $observedStates",
                        observedStates.none { it.state == ImapWorkerState.RECONNECTING || it.lastError.isNotEmpty() },
                    )
                }

                // 2. checkAllNow() returns 1 enabled worker and pulls silently added message immediately.
                mockServer.addInboxMessageSilently(
                    MockImapMessage(
                        uid = 501L,
                        internalDateWallMs = clock.currentWallTimeMs(),
                        rawBytes = "From: GitHub <noreply@github.com>\r\nSubject: Login code\r\n\r\nYour verification code is 654987.\r\n"
                            .toByteArray(StandardCharsets.UTF_8),
                    )
                )
                assertEquals(1, manager.checkAllNow())
                waitUntil(timeoutMs = 2_000L) { received.any { it.code == "654987" } }

                // 3. When silent reconnect immediately fails (next connection closed before greeting),
                // manager MUST honestly surface RECONNECTING with readable Chinese EOF hint.
                clock.advanceMs(35_000L)
                mockServer.dropNextConnections.set(1)
                mockServer.dropAllActiveConnections()
                waitUntil(timeoutMs = 2_000L) {
                    val st = manager.statusOf(acc.id)
                    st.state == ImapWorkerState.RECONNECTING && st.lastError.contains("EOF")
                }
            } finally {
                collectJob.cancel()
                manager.stopAndJoin()
            }
        } finally {
            scope.cancel()
            mockServer.close()
        }
    }

    @Test
    fun qqMailUsesSelectWithoutMarkingSeenAndRefreshesStaleInboxAndJunkViews() = runBlocking {
        val mockServer = LoopbackMockImapServer(
            advertiseIdle = true,
            enableJunk = true,
            suppressPushOnExamine = true,
            staleViewUntilReselect = true,
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val extracted = CopyOnWriteArrayList<IncomingOtp>()
        try {
            val store = LocalImapAccountStore(InMemoryImapBackend(), TestAesGcmCipher())
            val acc = store.upsertAccount(
                LocalImapAccountConfig(
                    id = "acc-qq-stale",
                    name = "QQ 主邮箱",
                    provider = "qq",
                    email = "1971775285@qq.com",
                    imapHost = "127.0.0.1",
                    imapPort = mockServer.port,
                    useTls = false,
                    password = "pw",
                    monitorSpam = true,
                    markReadOnCopy = false,
                    enabled = true,
                )
            ).getOrThrow()

            val jvmMonotonicClock = object : MonotonicClock {
                override fun elapsedRealtimeMs(): Long = System.nanoTime() / 1_000_000L
                override fun currentWallTimeMs(): Long = System.currentTimeMillis()
            }
            val manager = LocalImapManager(
                accountStore = store,
                onOtpExtracted = { extracted.add(it) },
                scope = scope,
                clock = jvmMonotonicClock,
                tuning = LocalImapWorkerTuning(
                    idleSegmentTimeoutMs = 30_000L, // Long primary IDLE proves spamCheckIntervalMs/unreliableIdleRefresh caps IDLE cleanly!
                    spamCheckIntervalMs = 100L,
                    unreliableIdleRefreshIntervalMs = 100L,
                    initialBackoffMs = 50L,
                    backoffJitterMaxMs = 0L,
                ),
            )
            try {
                waitUntil { mockServer.hasActiveIdleSocket() && manager.statusOf(acc.id).state == ImapWorkerState.IDLE }

                // 1. QQ Mail must open via SELECT (not EXAMINE) so server push is not suppressed.
                assertFalse("QQ Mail should open via SELECT instead of EXAMINE", mockServer.usedExamine.get())
                assertTrue("QQ Mail should open via SELECT", mockServer.usedSelectRw.get())

                // 2. Deliver Junk OTP AND INBOX OTP silently (no * EXISTS, stale view until re-SELECT).
                mockServer.pushJunkMessage(
                    MockImapMessage(
                        uid = 199L,
                        internalDateWallMs = System.currentTimeMillis(),
                        rawBytes = "From: 方舟Ai <arcabox@dalao666.xyz>\r\nSubject: [方舟Ai] 邮箱验证码\r\n\r\n您的验证码是：793285，15 分钟后失效。\r\n"
                            .toByteArray(StandardCharsets.UTF_8),
                    )
                )
                mockServer.addInboxMessageSilently(
                    MockImapMessage(
                        uid = 205L,
                        internalDateWallMs = System.currentTimeMillis(),
                        rawBytes = "From: GitHub <noreply@github.com>\r\nSubject: Verify\r\n\r\nYour verification code is 642810.\r\n"
                            .toByteArray(StandardCharsets.UTF_8),
                    )
                )

                waitUntil(timeoutMs = 3_000L) {
                    extracted.any { it.code == "793285" && it.fromSpam } &&
                        extracted.any { it.code == "642810" && !it.fromSpam }
                }

                // 3. Strict unread safety despite SELECT: BODY.PEEK only, 0 STORE, 0 seen flags, strictly 1 socket!
                assertTrue(mockServer.usedPeek.get())
                assertFalse(mockServer.usedNonPeek.get())
                assertTrue("markReadOnCopy=false must NEVER issue UID STORE", mockServer.storedSeenUids.isEmpty())
                assertFalse("No message may be marked seen", mockServer.anyMessageMarkedSeen())
                assertEquals(1, mockServer.maxConcurrentConnections.get())
            } finally {
                manager.stopAndJoin()
            }
        } finally {
            scope.cancel()
            mockServer.close()
        }
    }
}
