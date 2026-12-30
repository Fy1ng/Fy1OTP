package com.fy1ng.fy1otp.imap

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

fun interface ImapSocketConnector {
    @Throws(IOException::class)
    fun connect(
        host: String,
        port: Int,
        useTls: Boolean,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): Socket
}

/**
 * Default TCP / TLS socket connector enforcing strict RFC 2818 hostname verification
 * (`endpointIdentificationAlgorithm = "HTTPS"`) and explicit connect/handshake timeouts.
 */
object DefaultImapSocketConnector : ImapSocketConnector {
    @Throws(IOException::class)
    override fun connect(
        host: String,
        port: Int,
        useTls: Boolean,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): Socket {
        val rawSocket = Socket()
        try {
            rawSocket.connect(InetSocketAddress(host, port), connectTimeoutMs)
            rawSocket.soTimeout = readTimeoutMs
            if (!useTls) {
                return rawSocket
            }
            val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val sslSocket = sslFactory.createSocket(rawSocket, host, port, true) as SSLSocket
            try {
                sslSocket.soTimeout = readTimeoutMs
                sslSocket.sslParameters = sslSocket.sslParameters.apply {
                    endpointIdentificationAlgorithm = "HTTPS"
                }
                sslSocket.startHandshake()
                return sslSocket
            } catch (e: Exception) {
                runCatching { sslSocket.close() }
                throw e
            }
        } catch (e: Exception) {
            runCatching { rawSocket.close() }
            if (e is IOException) throw e
            throw IOException("IMAP TLS handshake failed: ${e.message}", e)
        }
    }
}

open class ImapException(message: String, cause: Throwable? = null) : IOException(message, cause)

class ImapDisconnectedException(message: String, cause: Throwable? = null) : ImapException(message, cause)

class ImapAuthException(message: String, cause: Throwable? = null) : ImapException(message, cause)

class ImapCommandException(
    val status: String,
    val serverText: String,
) : ImapException("IMAP $status: $serverText")

data class ImapSelectResult(
    val mailbox: String,
    val numMessages: Int,
    val uidValidity: Long,
    val uidNext: Long,
    val readOnly: Boolean,
)

data class ImapMailboxInfo(
    val rawName: String,
    val displayName: String,
    val attributes: Set<String>,
)

data class ImapMailboxStatus(
    val mailbox: String,
    val numMessages: Int,
    val uidNext: Long,
    val uidValidity: Long,
)

data class ImapFetchedMessage(
    val seqNum: Int,
    val uid: Long,
    val internalDateWallMs: Long?,
    val rfc822Size: Long,
    val rawBody: ByteArray? = null,
)

data class ImapIdleResult(
    val sawExists: Boolean,
    val wokeBySignal: Boolean,
    val wokeByTimeout: Boolean,
)

/**
 * Pure-Kotlin IMAP4rev1 (RFC 3501) + IDLE (RFC 2177) + ID (RFC 2971) client with ZERO third-party dependencies.
 *
 * Key protocol guarantees:
 * - Waits for untagged `* OK` greeting before sending any command (QQ Mail strict server safety).
 * - Uses RFC 3501 synchronizing literals `{N}\r\n` (awaiting `+ ` continuation) for arguments containing
 *   quotes, backslashes, control characters, or non-ASCII bytes.
 * - Reads all responses via byte-exact [ImapWireReader] (256 KiB literal cap) so binary/GB18030 bodies
 *   containing `* 99 EXISTS` or `A001 OK` never desync framing.
 * - Always fetches message bodies with `BODY.PEEK[]` so `\Seen` is never modified implicitly.
 * - Enforces segmented IDLE `soTimeout` + 12s strict `DONE` confirmation timeout + racing untagged drain.
 */
class DirectImapClient private constructor(
    private val socket: Socket,
    private val commandTimeoutMs: Int,
) : Closeable {

    private val wireReader = ImapWireReader(socket.getInputStream())
    private val output = BufferedOutputStream(socket.getOutputStream(), 4096)
    private val writeLock = Any()
    private val tagSeq = AtomicInteger(0)
    private val closed = AtomicBoolean(false)

    private val _capabilities = LinkedHashSet<String>()
    val capabilities: Set<String>
        get() = synchronized(_capabilities) { _capabilities.toSet() }

    val supportsIdle: Boolean
        get() = synchronized(_capabilities) {
            "IDLE" in _capabilities || "IMAP4REV2" in _capabilities
        }

    val supportsId: Boolean
        get() = synchronized(_capabilities) { "ID" in _capabilities }

    @Volatile
    var unilateralExistsSeen: Boolean = false
        private set

    fun consumeUnilateralExists(): Boolean {
        val had = unilateralExistsSeen
        unilateralExistsSeen = false
        return had
    }

    /**
     * Step 1: Must be called immediately after TCP/TLS connect before issuing any command.
     */
    @Throws(IOException::class)
    fun awaitGreeting() {
        setReadTimeout(commandTimeoutMs)
        while (true) {
            val resp = wireReader.readResponse()
                ?: throw ImapDisconnectedException("EOF waiting for IMAP greeting")
            val line = resp.firstLine
            parseCapabilitiesFromLine(line)
            if (isByeResponse(line)) {
                throw ImapDisconnectedException("Server closed connection on greeting: $line")
            }
            if (reGreetingOk.containsMatchIn(line)) {
                return
            }
        }
    }

    /**
     * Step 2: Authenticates using `LOGIN`, automatically switching to RFC 3501 synchronizing literals
     * `{byteLen}\r\n` when username/password contain quotes, backslashes, control chars, or non-ASCII bytes.
     */
    @Throws(IOException::class)
    fun login(username: String, password: String) {
        setReadTimeout(commandTimeoutMs)
        val result = try {
            executeCommandWithArgs("LOGIN", listOf(username, password))
        } catch (e: ImapCommandException) {
            // Never leak credentials in error messages.
            if (e.status.equals("NO", ignoreCase = true) || isAuthFailureText(e.serverText)) {
                throw ImapAuthException("邮箱认证失败: ${sanitizeServerError(e.serverText)}", e)
            }
            throw e
        }
        parseCapabilitiesFromLine(result.taggedLine)
    }

    /**
     * Step 2b: Authenticates via SASL XOAUTH2 (`AUTHENTICATE XOAUTH2`) for Microsoft Outlook/M365.
     *
     * Protocol guarantees:
     * - Uses `java.util.Base64.getEncoder()` (strict single-line base64, zero 76-char line wraps).
     * - Refreshes pre-auth CAPABILITY if greeting omitted `[CAPABILITY ...]` to detect `SASL-IR`.
     * - Supports both RFC 4959 single-step `SASL-IR` and standard 2-step `+ ` continuation.
     * - Acknowledges a server `+ <error-b64>` challenge with `\r\n` AT MOST ONCE so the server
     *   emits the final tagged `NO/BAD` instead of stalling until socket timeout.
     * - Never leaks access tokens in exceptions or logs.
     */
    @Throws(IOException::class)
    fun authenticateXoauth2(username: String, accessToken: String) {
        if (username.isBlank() || accessToken.isBlank()) {
            throw ImapAuthException("邮箱 OAuth2 凭据不完整，请重新授权")
        }
        if (capabilities.isEmpty()) {
            refreshCapabilities()
        }
        setReadTimeout(commandTimeoutMs)

        val saslPayload = "user=$username\u0001auth=Bearer $accessToken\u0001\u0001"
        val encoded = Base64.getEncoder().encodeToString(saslPayload.toByteArray(StandardCharsets.UTF_8))
        val useSaslIr = synchronized(_capabilities) { "SASL-IR" in _capabilities }

        val tag = nextTag()
        var initialResponseSent = false
        var errorAckSent = false
        if (useSaslIr) {
            writeRawLocked("$tag AUTHENTICATE XOAUTH2 $encoded\r\n")
            initialResponseSent = true
        } else {
            writeRawLocked("$tag AUTHENTICATE XOAUTH2\r\n")
        }

        while (true) {
            val resp = wireReader.readResponse()
                ?: throw ImapDisconnectedException("EOF waiting for XOAUTH2 response")
            val line = resp.firstLine
            if (isByeResponse(line)) {
                throw ImapDisconnectedException("Server closed connection during XOAUTH2")
            }
            if (line.startsWith("+")) {
                if (!initialResponseSent) {
                    writeRawLocked("$encoded\r\n")
                    initialResponseSent = true
                } else if (!errorAckSent) {
                    // Acknowledge XOAUTH2 JSON error challenge once so server emits final tagged NO/BAD.
                    writeRawLocked("\r\n")
                    errorAckSent = true
                } else {
                    throw ImapAuthException("邮箱 OAuth2 认证被服务器拒绝，请重新授权")
                }
                continue
            }
            if (isTaggedResponse(line, tag)) {
                val (status, text) = parseTaggedStatus(line)
                if (status.equals("OK", ignoreCase = true)) {
                    parseCapabilitiesFromLine(line)
                    return
                }
                if (status.equals("NO", ignoreCase = true) || isAuthFailureText(text)) {
                    throw ImapAuthException("微软 OAuth2 认证失败: ${sanitizeServerError(text)}")
                }
                throw ImapCommandException(status, sanitizeServerError(text))
            }
            if (parseExistsCount(line) != null) {
                unilateralExistsSeen = true
            }
        }
    }

    /**
     * Step 3: Refreshes post-auth capabilities (many servers only advertise `IDLE`/`ID` after LOGIN).
     */
    @Throws(IOException::class)
    fun refreshCapabilities(): Set<String> {
        setReadTimeout(commandTimeoutMs)
        val res = executeSimpleCommand("CAPABILITY")
        for (line in res.untaggedLines) {
            parseCapabilitiesFromLine(line.firstLine)
        }
        parseCapabilitiesFromLine(res.taggedLine)
        return capabilities
    }

    /**
     * Step 4: Sends RFC 2971 IMAP `ID` (required by NetEase 163/126/yeah.net before SELECT/EXAMINE).
     * Non-fatal `NO`/`BAD` responses are ignored cleanly.
     */
    @Throws(IOException::class)
    fun sendImapId(
        name: String = "Fy1OTP",
        version: String = "0.1.0",
        vendor: String = "Fy1OTP",
    ) {
        setReadTimeout(commandTimeoutMs)
        try {
            executeSimpleCommand(
                "ID (\"name\" \"${escapeQuoted(name)}\" \"version\" \"${escapeQuoted(version)}\" \"vendor\" \"${escapeQuoted(vendor)}\")"
            )
        } catch (_: ImapCommandException) {
            // Ignore non-fatal NO/BAD if server does not implement RFC 2971 ID.
        }
    }

    /**
     * Step 5: Opens a mailbox via `EXAMINE` (read-only) or `SELECT` (read-write).
     */
    @Throws(IOException::class)
    fun selectMailbox(mailbox: String, readOnly: Boolean): ImapSelectResult {
        setReadTimeout(commandTimeoutMs)
        val cmd = if (readOnly) "EXAMINE" else "SELECT"
        val res = try {
            executeCommandWithArgs(cmd, listOf(mailbox))
        } catch (e: ImapCommandException) {
            if (isAuthFailureText(e.serverText)) {
                throw ImapAuthException("邮箱访问被拒绝: ${sanitizeServerError(e.serverText)}", e)
            }
            throw e
        }

        var numMessages = 0
        var uidValidity = 0L
        var uidNext = 0L
        for (resp in res.untaggedLines) {
            val line = resp.firstLine
            parseExistsCount(line)?.let { numMessages = it }
            reUidValidity.find(line)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { uidValidity = it }
            reUidNext.find(line)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { uidNext = it }
        }
        val serverReadOnly = res.taggedLine.contains("[READ-ONLY]", ignoreCase = true)
        unilateralExistsSeen = false
        return ImapSelectResult(
            mailbox = mailbox,
            numMessages = numMessages,
            uidValidity = uidValidity,
            uidNext = uidNext,
            readOnly = readOnly || serverReadOnly,
        )
    }

    /**
     * Lists mailboxes (preferring RFC 6154 `RETURN (SPECIAL-USE)`, falling back to plain `LIST "" "*"`).
     */
    @Throws(IOException::class)
    fun listMailboxes(): List<ImapMailboxInfo> {
        setReadTimeout(commandTimeoutMs)
        val res = try {
            executeSimpleCommand("LIST \"\" \"*\" RETURN (SPECIAL-USE)")
        } catch (_: ImapCommandException) {
            executeSimpleCommand("LIST \"\" \"*\"")
        }
        val out = ArrayList<ImapMailboxInfo>()
        for (resp in res.untaggedLines) {
            parseListResponse(resp)?.let { out.add(it) }
        }
        return out
    }

    /**
     * Discovers the Junk/Spam mailbox on the SAME connection (Pass 1: `\Junk` special-use; Pass 2: common names).
     */
    @Throws(IOException::class)
    fun discoverSpamMailbox(primaryMailbox: String): String? {
        val boxes = try {
            listMailboxes()
        } catch (_: ImapCommandException) {
            return null
        }
        // Pass 1: RFC 6154 \Junk special-use attribute
        for (b in boxes) {
            if (b.rawName.equals(primaryMailbox, ignoreCase = true)) continue
            if (b.attributes.any { it.equals("\\Noselect", ignoreCase = true) }) continue
            if (b.attributes.any { it.equals("\\Junk", ignoreCase = true) }) {
                return b.rawName
            }
        }
        // Pass 2: Known Junk/Spam mailbox names (matching both raw and decoded Modified UTF-7 display name)
        for (b in boxes) {
            if (b.rawName.equals(primaryMailbox, ignoreCase = true)) continue
            if (b.attributes.any { it.equals("\\Noselect", ignoreCase = true) }) continue
            val candidates = listOf(b.rawName.trim().lowercase(), b.displayName.trim().lowercase())
            for (low in candidates) {
                if (knownSpamNames.any { target ->
                        low == target || low.endsWith("/$target") || low.endsWith(".$target")
                    }
                ) {
                    return b.rawName
                }
            }
        }
        return null
    }

    /**
     * Queries lightweight `STATUS <mailbox> (MESSAGES UIDNEXT UIDVALIDITY)` without changing selected mailbox.
     */
    @Throws(IOException::class)
    fun statusMailbox(mailbox: String): ImapMailboxStatus? {
        setReadTimeout(commandTimeoutMs)
        val res = try {
            executeCommandWithArgs("STATUS", listOf(mailbox), rawSuffix = "(MESSAGES UIDNEXT UIDVALIDITY)")
        } catch (_: ImapCommandException) {
            return null
        }
        for (resp in res.untaggedLines) {
            val meta = resp.metadataLine
            if (!meta.startsWith("* STATUS", ignoreCase = true)) continue
            val msgs = reStatusMessages.find(meta)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
            val uidNext = reStatusUidNext.find(meta)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
            val uidVal = reStatusUidValidity.find(meta)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
            return ImapMailboxStatus(
                mailbox = mailbox,
                numMessages = msgs,
                uidNext = uidNext,
                uidValidity = uidVal,
            )
        }
        return null
    }

    /**
     * Fetches metadata (`UID`, `INTERNALDATE`, `RFC822.SIZE`) by sequence number range for bounded startup catchup.
     */
    @Throws(IOException::class)
    fun fetchSeqMetadata(startSeq: Int, endSeq: Int): List<ImapFetchedMessage> {
        if (startSeq <= 0 || endSeq < startSeq) return emptyList()
        setReadTimeout(commandTimeoutMs)
        val res = executeSimpleCommand("FETCH $startSeq:$endSeq (UID INTERNALDATE RFC822.SIZE)")
        return parseFetchResponses(res.untaggedLines)
    }

    /**
     * Fetches messages with UID in `startUid:*`.
     * Callers MUST still filter `msg.uid <= cursor.lastProcessedUid` per RFC 3501 `(lastUid+1):*` tail semantics!
     * When [includeInlineBody] is true (ONLY on `* N EXISTS` wake), attaches `BODY.PEEK[]<0.inlineBodyMaxBytes>`.
     */
    @Throws(IOException::class)
    fun fetchUidRange(
        startUid: Long,
        includeInlineBody: Boolean,
        inlineBodyMaxBytes: Int = 131_072,
    ): List<ImapFetchedMessage> {
        val safeStart = startUid.coerceAtLeast(1L)
        setReadTimeout(commandTimeoutMs)
        val items = if (includeInlineBody) {
            "(UID INTERNALDATE RFC822.SIZE BODY.PEEK[]<0.$inlineBodyMaxBytes>)"
        } else {
            "(UID INTERNALDATE RFC822.SIZE)"
        }
        val res = executeSimpleCommand("UID FETCH $safeStart:* $items")
        return parseFetchResponses(res.untaggedLines)
    }

    /**
     * Fetches a single message body strictly with `BODY.PEEK[]` (never implicitly marking `\Seen`).
     */
    @Throws(IOException::class)
    fun fetchMessageBody(uid: Long, partialMaxBytes: Int = 131_072): ByteArray? {
        if (uid <= 0L) return null
        setReadTimeout(commandTimeoutMs)
        val bodyItem = if (partialMaxBytes > 0) {
            "BODY.PEEK[]<0.$partialMaxBytes>"
        } else {
            "BODY.PEEK[]"
        }
        val res = executeSimpleCommand("UID FETCH $uid (UID $bodyItem)")
        val parsed = parseFetchResponses(res.untaggedLines)
        return parsed.firstOrNull { it.uid == uid }?.rawBody ?: parsed.firstOrNull()?.rawBody
    }

    /**
     * Marks a specific UID as `\Seen` using silent store (`UID STORE <uid> +FLAGS.SILENT (\Seen)`).
     */
    @Throws(IOException::class)
    fun uidStoreSeen(uid: Long) {
        if (uid <= 0L) return
        setReadTimeout(commandTimeoutMs)
        executeSimpleCommand("UID STORE $uid +FLAGS.SILENT (\\Seen)")
    }

    /**
     * Sends `NOOP` for poll-mode keepalive / unilateral EXISTS flush.
     */
    @Throws(IOException::class)
    fun noop(): Boolean {
        setReadTimeout(commandTimeoutMs)
        val res = executeSimpleCommand("NOOP")
        var sawExists = false
        for (u in res.untaggedLines) {
            if (parseExistsCount(u.firstLine) != null) {
                sawExists = true
            }
        }
        return sawExists
    }

    /**
     * Enters RFC 2177 `IDLE`, waiting up to [idleSegmentTimeoutMs] (default 4 min) or until:
     * - Server pushes `* N EXISTS`
     * - [wakeSignal] triggers (mark-read / manual check / spam check)
     * - Parent [scope] cancels (socket closed immediately)
     *
     * Tightens `soTimeout` to [doneTimeoutMs] (default 12s) before sending `DONE\r\n` and drains
     * all racing untagged lines until the `IDLE` tagged `OK/NO/BAD` arrives.
     */
    @Throws(IOException::class)
    fun enterIdle(
        idleSegmentTimeoutMs: Long = 4 * 60 * 1000L,
        doneTimeoutMs: Long = 12_000L,
        wakeSignal: Channel<Unit>,
        scope: CoroutineScope,
    ): ImapIdleResult {
        if (wakeSignal.tryReceive().isSuccess) {
            return ImapIdleResult(sawExists = false, wokeBySignal = true, wokeByTimeout = false)
        }

        val idleTag = nextTag()
        setReadTimeout(doneTimeoutMs.toInt().coerceAtLeast(100))
        writeRawLocked("$idleTag IDLE\r\n")

        var sawExists = false
        // Wait for `+ ` continuation before entering IDLE wait state.
        while (true) {
            val resp = wireReader.readResponse()
                ?: throw ImapDisconnectedException("EOF waiting for IDLE continuation")
            val line = resp.firstLine
            if (isByeResponse(line)) {
                throw ImapDisconnectedException("Server sent BYE entering IDLE")
            }
            if (line.startsWith("+")) {
                break
            }
            if (parseExistsCount(line) != null) {
                sawExists = true
                continue
            }
            if (isTaggedResponse(line, idleTag)) {
                val (status, text) = parseTaggedStatus(line)
                throw ImapCommandException(status, text)
            }
        }

        val doneSent = AtomicBoolean(false)
        val idleFinished = AtomicBoolean(false)
        val wokeBySignal = AtomicBoolean(false)
        var wokeByTimeout = false
        var idleTaggedDone = false
        var taggedLine = ""

        if (sawExists) {
            // Racing EXISTS arrived before `+ `; terminate IDLE cleanly right away.
            if (doneSent.compareAndSet(false, true)) {
                writeRawLocked("DONE\r\n")
            }
        }

        setReadTimeout(
            if (sawExists) doneTimeoutMs.toInt().coerceAtLeast(100)
            else idleSegmentTimeoutMs.toInt().coerceAtLeast(100)
        )

        val wakeWatcher = scope.launch(Dispatchers.IO) {
            try {
                val rec = wakeSignal.receiveCatching()
                if (idleFinished.get()) {
                    if (rec.isSuccess) wakeSignal.trySend(Unit)
                    return@launch
                }
                if (rec.isClosed) {
                    closeQuietly()
                    return@launch
                }
                wokeBySignal.set(true)
                if (doneSent.compareAndSet(false, true)) {
                    try {
                        writeRawLocked("DONE\r\n")
                    } catch (_: IOException) {
                        closeQuietly()
                        return@launch
                    }
                }
                // Strict watchdog so a blackholed TCP connection never hangs after DONE\r\n.
                delay(doneTimeoutMs)
                if (!idleFinished.get()) {
                    closeQuietly()
                }
            } catch (_: CancellationException) {
                if (!idleFinished.get() && !scope.isActive) {
                    closeQuietly()
                }
            }
        }

        try {
            if (!sawExists) {
                while (true) {
                    val resp = try {
                        wireReader.readResponse()
                    } catch (_: SocketTimeoutException) {
                        wokeByTimeout = true
                        break
                    }
                    if (resp == null) {
                        throw ImapDisconnectedException("EOF during IDLE")
                    }
                    val line = resp.firstLine
                    if (isByeResponse(line)) {
                        throw ImapDisconnectedException("Server sent BYE during IDLE")
                    }
                    if (isTaggedResponse(line, idleTag)) {
                        doneSent.set(true)
                        idleTaggedDone = true
                        taggedLine = line
                        break
                    }
                    if (parseExistsCount(line) != null) {
                        sawExists = true
                        if (!doneSent.get()) {
                            break
                        }
                    }
                }
            }

            if (!idleTaggedDone) {
                setReadTimeout(doneTimeoutMs.toInt().coerceAtLeast(100))
                if (doneSent.compareAndSet(false, true)) {
                    writeRawLocked("DONE\r\n")
                }
                while (true) {
                    val resp = wireReader.readResponse()
                        ?: throw ImapDisconnectedException("EOF waiting for IDLE DONE confirmation")
                    val line = resp.firstLine
                    if (isByeResponse(line)) {
                        throw ImapDisconnectedException("Server sent BYE waiting for IDLE DONE")
                    }
                    if (parseExistsCount(line) != null) {
                        sawExists = true
                    }
                    if (isTaggedResponse(line, idleTag)) {
                        taggedLine = line
                        break
                    }
                }
            }
        } finally {
            doneSent.set(true)
            idleFinished.set(true)
            wakeWatcher.cancel()
        }

        setReadTimeout(commandTimeoutMs)
        val (status, text) = parseTaggedStatus(taggedLine)
        if (!status.equals("OK", ignoreCase = true)) {
            throw ImapCommandException(status, text)
        }
        return ImapIdleResult(
            sawExists = sawExists,
            wokeBySignal = wokeBySignal.get(),
            wokeByTimeout = wokeByTimeout,
        )
    }

    fun logoutQuietly() {
        if (closed.get()) return
        try {
            setReadTimeout(2_000)
            val tag = nextTag()
            writeRawLocked("$tag LOGOUT\r\n")
            while (true) {
                val resp = wireReader.readResponse() ?: break
                if (isTaggedResponse(resp.firstLine, tag)) break
            }
        } catch (_: Exception) {
        } finally {
            closeQuietly()
        }
    }

    override fun close() {
        closeQuietly()
    }

    fun closeQuietly() {
        if (closed.compareAndSet(false, true)) {
            runCatching { socket.close() }
        }
    }

    private data class CommandResult(
        val taggedLine: String,
        val untaggedLines: List<ImapWireResponse>,
    )

    @Throws(IOException::class)
    private fun executeSimpleCommand(commandBody: String): CommandResult {
        val tag = nextTag()
        writeRawLocked("$tag $commandBody\r\n")
        return readUntilTagged(tag)
    }

    @Throws(IOException::class)
    private fun executeCommandWithArgs(
        command: String,
        args: List<String>,
        rawSuffix: String = "",
    ): CommandResult {
        val tag = nextTag()
        val untagged = ArrayList<ImapWireResponse>()
        val chunk = StringBuilder(64)
        chunk.append(tag).append(' ').append(command)

        for (arg in args) {
            if (!needsSynchronizingLiteral(arg)) {
                chunk.append(" \"").append(arg).append('"')
            } else {
                val argBytes = arg.toByteArray(StandardCharsets.UTF_8)
                chunk.append(" {").append(argBytes.size).append("}\r\n")
                writeRawLocked(chunk.toString())
                chunk.setLength(0)

                // Await RFC 3501 `+ ` continuation before sending literal octets.
                awaitLiteralContinuation(tag, untagged)
                writeBytesLocked(argBytes)
            }
        }

        if (rawSuffix.isNotEmpty()) {
            chunk.append(' ').append(rawSuffix)
        }
        chunk.append("\r\n")
        writeRawLocked(chunk.toString())

        val tail = readUntilTagged(tag, untagged)
        return tail
    }

    @Throws(IOException::class)
    private fun awaitLiteralContinuation(tag: String, untagged: MutableList<ImapWireResponse>) {
        while (true) {
            val resp = wireReader.readResponse()
                ?: throw ImapDisconnectedException("EOF waiting for IMAP literal continuation")
            val line = resp.firstLine
            if (isByeResponse(line)) {
                throw ImapDisconnectedException("Server sent BYE waiting for literal continuation")
            }
            if (line.startsWith("+")) {
                return
            }
            if (isTaggedResponse(line, tag)) {
                val (status, text) = parseTaggedStatus(line)
                throw ImapCommandException(status, text)
            }
            if (parseExistsCount(line) != null) {
                unilateralExistsSeen = true
            }
            untagged.add(resp)
        }
    }

    @Throws(IOException::class)
    private fun readUntilTagged(
        tag: String,
        untagged: MutableList<ImapWireResponse> = ArrayList(),
    ): CommandResult {
        while (true) {
            val resp = wireReader.readResponse()
                ?: throw ImapDisconnectedException("EOF waiting for IMAP tagged response $tag")
            val line = resp.firstLine
            if (isByeResponse(line)) {
                throw ImapDisconnectedException("Server sent BYE: $line")
            }
            if (isTaggedResponse(line, tag)) {
                val (status, text) = parseTaggedStatus(line)
                if (!status.equals("OK", ignoreCase = true)) {
                    throw ImapCommandException(status, text)
                }
                return CommandResult(taggedLine = line, untaggedLines = untagged)
            }
            if (parseExistsCount(line) != null) {
                unilateralExistsSeen = true
            }
            untagged.add(resp)
        }
    }

    private fun parseCapabilitiesFromLine(line: String) {
        val mBracket = reBracketCapabilities.find(line)
        if (mBracket != null) {
            addCapabilities(mBracket.groupValues[1])
            return
        }
        val mUntagged = reUntaggedCapabilities.find(line)
        if (mUntagged != null) {
            addCapabilities(mUntagged.groupValues[1])
        }
    }

    private fun addCapabilities(rawList: String) {
        synchronized(_capabilities) {
            for (tok in rawList.split(' ', '\t')) {
                val t = tok.trim().uppercase(Locale.US)
                if (t.isNotEmpty()) _capabilities.add(t)
            }
        }
    }

    private fun parseFetchResponses(responses: List<ImapWireResponse>): List<ImapFetchedMessage> {
        val out = ArrayList<ImapFetchedMessage>(responses.size)
        for (resp in responses) {
            val first = resp.firstLine
            val headerMatch = reFetchHeader.find(first) ?: continue
            val seqNum = headerMatch.groupValues[1].toIntOrNull() ?: 0
            val meta = resp.metadataLine
            val uid = reFetchUid.find(meta)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
            if (uid <= 0L) continue
            val size = reFetchSize.find(meta)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
            val internalDateStr = reFetchInternalDate.find(meta)?.groupValues?.getOrNull(1)
            val internalDateMs = internalDateStr?.let { parseInternalDate(it) }
            val bodyBytes = extractBodyLiteral(resp)
            out.add(
                ImapFetchedMessage(
                    seqNum = seqNum,
                    uid = uid,
                    internalDateWallMs = internalDateMs,
                    rfc822Size = size,
                    rawBody = bodyBytes,
                )
            )
        }
        out.sortBy { it.uid }
        return out
    }

    private fun extractBodyLiteral(resp: ImapWireResponse): ByteArray? {
        val parts = resp.parts
        for (i in 0 until parts.size - 1) {
            val p = parts[i]
            val next = parts[i + 1]
            if (p is ImapWirePart.Text && next is ImapWirePart.Literal) {
                val upper = p.value.uppercase(Locale.US)
                if (upper.contains("BODY[") || upper.contains("RFC822")) {
                    return next.bytes
                }
            }
        }
        return resp.literals.firstOrNull()?.bytes
    }

    private fun parseListResponse(resp: ImapWireResponse): ImapMailboxInfo? {
        val first = resp.firstLine
        val m = reListPrefix.find(first) ?: return null
        val rawAttrs = m.groupValues[1]
        val attrs = rawAttrs.split(' ', '\t').map { it.trim() }.filter { it.isNotEmpty() }.toSet()

        val rawName: String = if (resp.literals.isNotEmpty()) {
            String(resp.literals.last().bytes, StandardCharsets.ISO_8859_1)
        } else {
            val remainder = first.substring(m.range.last + 1).trim()
            if (remainder.length >= 2 && remainder.startsWith('"') && remainder.endsWith('"')) {
                remainder.substring(1, remainder.length - 1)
                    .replace("\\\"", "\"")
                    .replace("\\\\", "\\")
            } else {
                remainder
            }
        }
        if (rawName.isEmpty()) return null
        return ImapMailboxInfo(
            rawName = rawName,
            displayName = decodeImapUtf7(rawName),
            attributes = attrs,
        )
    }

    private fun nextTag(): String = "A" + tagSeq.incrementAndGet().toString().padStart(3, '0')

    private fun setReadTimeout(ms: Int) {
        if (!closed.get()) {
            runCatching { socket.soTimeout = ms.coerceAtLeast(100) }
        }
    }

    @Throws(IOException::class)
    private fun writeRawLocked(text: String) {
        writeBytesLocked(text.toByteArray(StandardCharsets.ISO_8859_1))
    }

    @Throws(IOException::class)
    private fun writeBytesLocked(bytes: ByteArray) {
        synchronized(writeLock) {
            output.write(bytes)
            output.flush()
        }
    }

    companion object {
        private val reGreetingOk = Regex("""^\*\s+(?i)(OK|PREAUTH)(?:\s|$)""")
        private val reBye = Regex("""^\*\s+(?i)BYE(?:\s|$)""")
        private val reExists = Regex("""^\*\s+(\d+)\s+(?i)EXISTS(?:\s|$)""")
        private val reUidValidity = Regex("""(?i)\[UIDVALIDITY\s+(\d+)]""")
        private val reUidNext = Regex("""(?i)\[UIDNEXT\s+(\d+)]""")
        private val reBracketCapabilities = Regex("""(?i)\[CAPABILITY\s+([^\]]+)]""")
        private val reUntaggedCapabilities = Regex("""^\*\s+(?i)CAPABILITY\s+(.+)$""")
        private val reFetchHeader = Regex("""^\*\s+(\d+)\s+(?i)FETCH\s*\(""")
        private val reFetchUid = Regex("""(?i)\bUID\s+(\d+)\b""")
        private val reFetchSize = Regex("""(?i)\bRFC822\.SIZE\s+(\d+)\b""")
        private val reFetchInternalDate = Regex("(?i)\\bINTERNALDATE\\s+\"([^\"]+)\"")
        private val reStatusMessages = Regex("""(?i)\bMESSAGES\s+(\d+)\b""")
        private val reStatusUidNext = Regex("""(?i)\bUIDNEXT\s+(\d+)\b""")
        private val reStatusUidValidity = Regex("""(?i)\bUIDVALIDITY\s+(\d+)\b""")
        private val reListPrefix = Regex("""^\*\s+(?i)LIST\s+\(([^)]*)\)\s+(?:"(?:\\.|[^"])*"|NIL)\s+""")

        private val internalDateFormatters = listOf(
            DateTimeFormatter.ofPattern("d-MMM-yyyy HH:mm:ss Z", Locale.US),
            DateTimeFormatter.ofPattern("dd-MMM-yyyy HH:mm:ss Z", Locale.US),
        )

        private val knownSpamNames = listOf(
            "junk", "spam", "垃圾邮件", "垃圾箱", "junk e-mail", "junk email",
            "bulk mail", "[gmail]/spam", "inbox.junk", "inbox.spam", "inbox/junk", "inbox/spam",
        )

        @Throws(IOException::class)
        fun connect(
            host: String,
            port: Int,
            useTls: Boolean,
            connectTimeoutMs: Int = 10_000,
            commandTimeoutMs: Int = 15_000,
            connector: ImapSocketConnector = DefaultImapSocketConnector,
        ): DirectImapClient {
            val sock = connector.connect(
                host = host,
                port = port,
                useTls = useTls,
                connectTimeoutMs = connectTimeoutMs,
                readTimeoutMs = commandTimeoutMs,
            )
            return DirectImapClient(sock, commandTimeoutMs)
        }

        internal fun needsSynchronizingLiteral(value: String): Boolean {
            return value.any { ch ->
                ch == '"' || ch == '\\' || ch.code < 0x20 || ch.code >= 0x7F
            }
        }

        internal fun parseExistsCount(line: String): Int? =
            reExists.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 }

        internal fun isByeResponse(line: String): Boolean =
            reBye.containsMatchIn(line)

        internal fun isTaggedResponse(line: String, tag: String): Boolean {
            if (!line.startsWith(tag)) return false
            return line.length > tag.length && line[tag.length] == ' '
        }

        internal fun parseTaggedStatus(line: String): Pair<String, String> {
            val sp1 = line.indexOf(' ')
            if (sp1 < 0) return "BAD" to line
            val rest = line.substring(sp1 + 1).trimStart()
            val sp2 = rest.indexOf(' ')
            return if (sp2 < 0) {
                rest.uppercase(Locale.US) to ""
            } else {
                rest.substring(0, sp2).uppercase(Locale.US) to rest.substring(sp2 + 1).trim()
            }
        }

        internal fun parseInternalDate(raw: String): Long? {
            val trimmed = raw.trim().replace(Regex("""\s+"""), " ")
            for (fmt in internalDateFormatters) {
                try {
                    return ZonedDateTime.parse(trimmed, fmt).toInstant().toEpochMilli()
                } catch (_: Exception) {
                }
            }
            return null
        }

        internal fun isAuthFailureText(text: String): Boolean {
            val low = text.lowercase(Locale.US)
            return low.contains("authenticationfailed") ||
                low.contains("authorizationfailed") ||
                low.contains("authentication failed") ||
                low.contains("authenticate failed") ||
                low.contains("authenticated but not connected") ||
                low.contains("invalid credentials") ||
                low.contains("login failed") ||
                low.contains("unsafe login") ||
                low.contains("incorrect username") ||
                low.contains("invalid password") ||
                low.contains("err.login") ||
                low.contains("authorize")
        }

        private fun sanitizeServerError(raw: String): String =
            raw.trim().replace(Regex("""[\r\n]+"""), " ").take(120).ifEmpty { "认证失败" }

        private fun escapeQuoted(value: String): String =
            value.replace("\\", "\\\\").replace("\"", "\\\"")

        /**
         * Decodes RFC 3501 Modified UTF-7 mailbox names (e.g. `&V4NXPpCuTvY-` -> `垃圾邮件`).
         */
        internal fun decodeImapUtf7(input: String): String {
            if (!input.contains('&')) return input
            val out = StringBuilder(input.length)
            var i = 0
            while (i < input.length) {
                if (input[i] != '&') {
                    out.append(input[i++])
                    continue
                }
                val dash = input.indexOf('-', i + 1)
                if (dash < 0) {
                    out.append(input.substring(i))
                    break
                }
                if (dash == i + 1) {
                    out.append('&')
                    i = dash + 1
                    continue
                }
                val b64 = input.substring(i + 1, dash).replace(',', '/')
                val decoded = MimeEmailParser.decodeBase64Lenient(b64.toByteArray(StandardCharsets.ISO_8859_1))
                if (decoded.size >= 2 && decoded.size % 2 == 0) {
                    out.append(String(decoded, StandardCharsets.UTF_16BE))
                } else {
                    out.append(input.substring(i, dash + 1))
                }
                i = dash + 1
            }
            return out.toString()
        }
    }
}
